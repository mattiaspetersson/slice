/*
The shared part of SlcVSTi and SlcVSTFx: opening a plugin with the VSTPlugin
extension (https://github.com/Spacechild1/vstplugin), turning its parameters
into event keys, presets, and the bookkeeping that avoids sending the same
values again and again. Not used directly.

Parameters:
Every parameter of the plugin becomes an event key. The key is the parameter
name written in camel case, "Filter Cutoff" -> \filterCutoff. printParams
lists them all (the subclasses decide how clashes with other keys are
resolved). The value is a number from 0 to 1 (or a string for plugins that
accept it), or an SlcMod whose output is in the range 0 to 1. An SlcMod is
mapped to the parameter, so the plugin follows it continuously.
The program and preset keys (see presetKey and programKey) select one of the
plugin's programs, or load a preset by name, index or file path (see loadPreset).
Presets are for plugins whose own presets are not exposed as VST programs.
*/

SlcVSTPlugin {
	classvar probeLock; // only one plugin search at a time

	var <plugin, <program, <useEditor;
	var <synth, <controller, <ready;
	var paramKeys;  // key -> parameter index
	var paramInfo;  // key -> (index, name, label)
	var values;     // parameter index -> last value that was sent
	var mapped;     // parameter index -> the SlcMod it is mapped to
	var preset;     // the preset that was loaded last
	var deferred;   // key -> function to run when the plugin is ready (preset, editor, gui)
	var <>postEdits; // post the keys and values of parameters that are changed in the editor

	*probeLock { ^probeLock ?? { probeLock = Semaphore(1) } }

	*new { |plugin, program, editor = true|
		^super.newCopyArgs(plugin, program, editor).init
	}

	init {
		ready = false;
		postEdits = true;
		deferred = IdentityDictionary.new;
		paramKeys = IdentityDictionary.new;
		paramInfo = IdentityDictionary.new;
		values = IdentityDictionary.new;
		mapped = IdentityDictionary.new;
	}

	// ---------- to be defined by the subclasses ----------

	// the name of the synth definition that hosts the plugin
	defName { ^this.subclassResponsibility(thisMethod) }

	// the event keys that select a preset and a program
	presetKey { ^\vstPreset }
	programKey { ^\vstProgram }

	// the final event key for a parameter
	prFinalKey { |key, reserved|
		var str;
		if(reserved.includes(key)) {
			str = key.asString;
			key = ("vst" ++ str[0].toUpper.asString ++ str.drop(1)).asSymbol;
		};
		^key
	}

	// ---------- plugin ----------

	free {
		ready = false;
		mapped.do { |mod| mod.removeDependant(this) };
		mapped.clear;
		controller !? { |c| c.close };
		synth !? { |s| s.free };
		controller = nil;
		synth = nil;
	}

	// called for every event that plays this instrument (or any event, for an effect)
	setFromEvent { |envir|
		var ops = List.new;

		if(ready.not) { ^this };

		envir.keysValuesDo { |key, value|
			var idx = paramKeys[key];
			if(idx.notNil) {
				if(value.isKindOf(SlcMod)) {
					if(mapped[idx] !== value) { ops.add([\map, idx, value]) };
				} {
					if(value.isNumber or: { value.isString }) {
						if(mapped[idx].notNil or: { values[idx] != value }) {
							ops.add([\set, idx, value]);
						};
					};
				};
			};
		};

		// presets store the whole state of the plugin. Loading is asynchronous and
		// suspends the plugin while it runs, so it is not part of the bundle.
		envir[this.presetKey] !? { |p|
			if(p != preset) {
				preset = p;
				values.clear;
				this.loadPreset(p);
			};
		};

		envir[this.programKey] !? { |p|
			if(p != program) { ops.add([\program, p]) };
		};

		if(ops.notEmpty) {
			// one bundle, sent with the server latency like the notes
			SLiCE.instance.server.bind {
				ops.do { |op|
					var idx = op[1], value = op[2];
					switch(op[0],
						\set, {
							controller.set(idx, value);
							values[idx] = value;
							mapped.removeAt(idx);
						},
						\map, {
							value.start;
							controller.map(idx, value.ndefBus);
							mapped[idx] = value;
							values.removeAt(idx);
							value.addDependant(this);
						},
						\program, {
							controller.program_(idx);
							program = idx;
							values.clear;
						}
					);
				};
			};
		};
	}

	// an SlcMod that stops frees its bus, so let go of the parameters
	// that were mapped to it
	update { |who, what|
		var idxs;
		if(what == \stop) {
			idxs = mapped.select { |mod| mod === who }.keys.asArray;
			if(idxs.notEmpty) {
				idxs.do { |i| mapped.removeAt(i) };
				if(ready) {
					SLiCE.instance.server.bind { controller.unmap(*idxs) };
				};
			};
			who.removeDependant(this);
		};
	}

	// event key -> parameter index
	params { ^paramKeys.copy }

	printParams {
		paramInfo.keys.asArray.sort { |a, b|
			paramInfo[a][\index] < paramInfo[b][\index]
		}.do { |key|
			var p = paramInfo[key];
			var label = if(p[\label].size > 0) { " (" ++ p[\label] ++ ")" } { "" };
			("\\" ++ key ++ " -> [" ++ p[\index] ++ "] " ++ p[\name] ++ label).postln;
		};
	}

	// presets: dial in a sound in the editor, then savePreset(\name).
	// loadPreset takes a name or index, or the path of an .fxp / .vstpreset file.
	savePreset { |name, action|
		controller !? { |c| c.savePreset(name, action) }
	}

	// if the plugin is not open yet, the preset is loaded as soon as it is
	loadPreset { |p, action|
		if(ready.not) {
			deferred[\preset] = { this.loadPreset(p, action) };
			^this
		};
		if(p.isString and: { p.includes($/) }) {
			controller.readProgram(p, action)
		} {
			controller.loadPreset(p, action)
		};
	}

	printPresets { controller !? { |c| c.info.printPresets } }

	// forget what has been sent, so that the next event sends its preset,
	// program and parameters again. Slc.play does this automatically.
	resync {
		preset = nil;
		program = nil;
		values.clear;
	}

	program_ { |n|
		program = n;
		if(ready) {
			SLiCE.instance.server.bind { controller.program_(n) };
			values.clear;
		};
	}

	// show the native editor of the plugin (needs useEditor, which is the default).
	// If the plugin is not open yet, this happens as soon as it is.
	editor { |show = true|
		if(ready.not) {
			deferred[\editor] = { this.editor(show) };
			^this
		};
		controller.editor(show);
	}

	// the generic parameter window
	gui {
		if(ready.not) {
			deferred[\gui] = { this.gui };
			^this
		};
		controller.gui;
	}

	// ---------- private ----------

	// opening a plugin by name needs it to have been probed on the server.
	// Must be called from inside a Routine.
	prEnsureProbed { |server|
		var cond;
		var isPath = plugin.asString.includes($/);

		if(isPath.not) {
			// two searches at the same time make each other fail, so they queue up
			SlcVSTPlugin.probeLock.wait;
			{
				if(VSTPlugin.plugins(server)[plugin.asSymbol].isNil) {
					cond = Condition(false);
					VSTPlugin.search(server, verbose: false, action: {
						cond.test = true;
						cond.signal;
					});
					cond.wait;
				};
			}.protect { SlcVSTPlugin.probeLock.signal };

			if(VSTPlugin.plugins(server)[plugin.asSymbol].isNil) {
				"%: no plugin called '%' found.".format(this.class.name, plugin).warn;
			};
		};
	}

	// opens the plugin in the synth that has just been created.
	// Must be called from inside a Routine.
	prOpen { |slc, label|
		var cond = Condition(false), success;

		slc.server.sync;
		controller = VSTPluginController(synth, \vsti);

		// opening is asynchronous
		controller.open(plugin, editor: useEditor, verbose: false, action: { |c, ok|
			success = ok;
			cond.test = true;
			cond.signal;
		});
		cond.wait;

		if(success == true) {
			this.prBuildParams(slc);
			program !? { controller.program_(program) };

			// parameters that are changed in the plugin editor are posted as event keys
			controller.parameterAutomated = { |index, value|
				if(postEdits == true) { this.prPostEdit(index, value) };
			};

			ready = true;
			[\preset, \editor, \gui].do { |k| deferred.removeAt(k) !? { |f| f.value } };
			"%: '%' is ready, % parameters (see printParams).".format(
				this.class.name, label, paramKeys.size
			).postln;
		} {
			"%: could not open '%'.".format(this.class.name, plugin).warn;
		};
	}

	prPostEdit { |index, value|
		var key = paramKeys.findKeyForValue(index);
		var shown = if(value.isNumber) { value.round(0.001) } { value };
		if(key.notNil) {
			("\\" ++ key ++ ", " ++ shown ++ ",").postln;
		} {
			"parameter % changed: %".format(index, shown).postln;
		};
	}

	prBuildParams { |slc|
		var reserved = this.prReservedKeys(slc);

		paramKeys = IdentityDictionary.new;
		paramInfo = IdentityDictionary.new;

		controller.info.parameters.do { |p, i|
			var key = this.prFinalKey(this.prKey(p.name, i), reserved);

			if(paramKeys.includesKey(key)) {
				key = (key.asString ++ i).asSymbol;
			};

			paramKeys[key] = i;
			paramInfo[key] = (index: i, name: p.name, label: p.label);
		};
	}

	// event keys that are already taken
	prReservedKeys { |slc|
		var controls = SynthDescLib.global[this.defName] !? { |d|
			d.controlNames.collect { |n| n.asSymbol }
		};

		^(
			[
				\amp, \pan, \freq, \dur, \legato, \sustain, \note, \degree, \octave,
				\scale, \root, \mtranspose, \ctranspose, \detune, \strum, \lag,
				\timingOffset, \type, \sound, \instrument, \channels, \out, \group,
				\delta, \stretch, \midinote, \prob, \div, \divEnv, \divCurve, \manual,
				\slcKey, \numVoices, \bendRange, \tail, \vstProgram, \vstPreset, \vst, \midicmd, \chan,
				\tempo, \gtranspose, \harmonic, \velocity, \stepsPerOctave, \octaveRatio
			]
			++ slc.reservedSynthControls
			++ (controls ? [])
			++ slc.fx.keys.asArray
		).asSet
	}

	// "Filter Cutoff" -> \filterCutoff
	prKey { |name, index|
		var words = List.new, word = "";
		var key;

		name.asString.do { |c|
			if(c.isAlphaNum) {
				word = word ++ c.asString;
			} {
				if(word.size > 0) { words.add(word); word = "" };
			};
		};
		if(word.size > 0) { words.add(word) };

		if(words.isEmpty) { ^("param" ++ index).asSymbol };

		key = words.collect { |w, j|
			if(j == 0) {
				w.toLower
			} {
				w[0].toUpper.asString ++ w.drop(1).toLower
			}
		}.join;

		// a key can't start with a digit
		if(key[0].isDecDigit) { key = "p" ++ key };

		^key.asSymbol
	}
}