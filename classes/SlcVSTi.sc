/*
A VST instrument for SLiCE, using the VSTPlugin extension
(https://github.com/Spacechild1/vstplugin).

  l.addSound(\polysix, SlcVSTi("Polysix"));
  l.vst(\polysix).printParams;   // shows the event keys for the parameters

  Slc(\p,
      \sound, \polysix,
      \degree, Pseq([0, 2, 4, 7], inf),
      \dur, 0.25,
      \numVoices, 4,                         // like any MIDI instrument
      \filterCutoff, Pwhite(0.2, 0.9),       // a plugin parameter, 0 to 1
      \resonance, SlcMod(\lfo, { SinOsc.kr(0.1).range(0, 1) })
  ).play;

The plugin runs in a synth that is built from the same wrapper as the other
SLiCE sounds, so filter, delay, saturation, waveshaping and the sends work
as they do for the hardware inputs. Notes are played as MIDI with the
\bendMidi event type, which sends pitch bend on one channel per voice for
microtonal tunings.

Parameters:
Every parameter of the plugin becomes an event key. The key is the parameter
name written in camel case, "Filter Cutoff" -> \filterCutoff. If that name
is already used by SLiCE (\pan, \reverb, ...) it gets a vst prefix, \vstPan,
and if two parameters get the same key, the index is added. printParams
lists them all.
The value is a number from 0 to 1 (or a string for plugins that accept it),
or an SlcMod whose output is in the range 0 to 1. An SlcMod is mapped to the
parameter, so the plugin follows it continuously.
\vstProgram selects one of the plugin's programs.
\vstPreset loads a preset by name, index or file path (see loadPreset). Use it
for plugins whose own presets are not exposed as VST programs.
*/

SlcVSTi {
	classvar <defName = \slcVstInstrument;

	var <plugin, <program, <useEditor;
	var <synth, <controller, <ready;
	var paramKeys;  // key -> parameter index
	var paramInfo;  // key -> (index, name, label)
	var values;     // parameter index -> last value that was sent
	var mapped;     // parameter index -> the SlcMod it is mapped to
	var preset;     // the preset that was loaded last

	*new { |plugin, program, editor = true|
		^super.newCopyArgs(plugin, program, editor).init
	}

	init {
		ready = false;
		paramKeys = IdentityDictionary.new;
		paramInfo = IdentityDictionary.new;
		values = IdentityDictionary.new;
		mapped = IdentityDictionary.new;
	}

	// the synth that plays the plugin. Wrapped like the other SLiCE sounds,
	// so it has the same controls as the hardware input synths.
	*buildSynthDefs {
		SLiCE.buildSynthDefs(defName, { |freq, gate, atk, rel, buf, loop|
			var sig;
			sig = VSTPlugin.ar(nil, 2, id: \vsti);
			sig = FreqShift.ar(sig, freq.clip(0.0, 20000.0));
		}, \stereo);
	}

	// Called by SLiCE when the instrument is added, and again after Cmd-.
	// Creates the synth, opens the plugin and finds its parameters.
	start { |name, slc|
		var server = slc.server;

		ready = false;
		values.clear;
		mapped.clear;
		preset = nil;

		fork {
			var cond, success;

			this.prEnsureProbed(server);

			synth = Synth(defName, [
				\fxOut, SlcSends.instrumentBus(name).index,
				\out, slc.masterBus.index,
				\reverbOut, slc.reverbBus.index,
				\amp, 1.0,
				\done, 0
			], slc.synthGroup);
			slc.midiInstruments[name][\hwInputSynth] = synth;
			server.sync;

			controller = VSTPluginController(synth, \vsti);

			// opening is asynchronous
			cond = Condition(false);
			controller.open(plugin, editor: useEditor, verbose: false, action: { |c, ok|
				success = ok;
				cond.test = true;
				cond.signal;
			});
			cond.wait;

			if(success == true) {
				this.prBuildParams(slc);
				program !? { controller.program_(program) };
				ready = true;
				"SlcVSTi: '%' is ready, % parameters (see printParams).".format(
					name, paramKeys.size
				).postln;
			} {
				"SlcVSTi: could not open '%'.".format(plugin).warn;
			};
		};
	}

	free {
		ready = false;
		mapped.do { |mod| mod.removeDependant(this) };
		mapped.clear;
		controller !? { |c| c.close };
		synth !? { |s| s.free };
		controller = nil;
		synth = nil;
	}

	// ---------- parameters ----------

	// called for every event that plays this instrument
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
		envir[\vstPreset] !? { |p|
			if(p != preset) {
				preset = p;
				values.clear;
				this.loadPreset(p);
			};
		};

		envir[\vstProgram] !? { |p|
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

	// ---------- plugin ----------

	// presets: dial in a sound in the editor, then savePreset(\name).
	// loadPreset takes a name or index, or the path of an .fxp / .vstpreset file.
	savePreset { |name, action|
		controller !? { |c| c.savePreset(name, action) }
	}

	loadPreset { |p, action|
		controller !? { |c|
			if(p.isString and: { p.includes($/) }) {
				c.readProgram(p, action)
			} {
				c.loadPreset(p, action)
			};
		}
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

	// show the native editor of the plugin (needs useEditor, which is the default)
	editor { |show = true| controller !? { |c| c.editor(show) } }

	// the generic parameter window
	gui { controller !? { |c| c.gui } }

	// ---------- private ----------

	// opening a plugin by name needs it to have been probed on the server
	prEnsureProbed { |server|
		var cond;
		var isPath = plugin.asString.includes($/);

		if(isPath.not and: { VSTPlugin.plugins(server)[plugin.asSymbol].isNil }) {
			cond = Condition(false);
			VSTPlugin.search(server, verbose: false, action: {
				cond.test = true;
				cond.signal;
			});
			cond.wait;
			if(VSTPlugin.plugins(server)[plugin.asSymbol].isNil) {
				"SlcVSTi: no plugin called '%' found.".format(plugin).warn;
			};
		};
	}

	prBuildParams { |slc|
		var reserved = this.prReservedKeys(slc);

		paramKeys = IdentityDictionary.new;
		paramInfo = IdentityDictionary.new;

		controller.info.parameters.do { |p, i|
			var key = this.prKey(p.name, i);
			var str;

			if(reserved.includes(key)) {
				str = key.asString;
				key = ("vst" ++ str[0].toUpper.asString ++ str.drop(1)).asSymbol;
			};
			if(paramKeys.includesKey(key)) {
				key = (key.asString ++ i).asSymbol;
			};

			paramKeys[key] = i;
			paramInfo[key] = (index: i, name: p.name, label: p.label);
		};
	}

	// event keys that are already taken
	prReservedKeys { |slc|
		var controls = SynthDescLib.global[defName] !? { |d|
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