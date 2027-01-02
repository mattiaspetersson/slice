SLiCE {
	var pathToSounds;
	var <server, serverOptions, <tempoClock;
	var <synthGroup, <fxGroup, <masterBus, <reverbBus, masterSynth, <buffers, masterParams;
	var <waveshaperBuffers, <fx, <fxBus;
	var currentlyLoadedSynthDefs, <midiInstruments, <cvInstruments, <reservedSynthControls;
	var <externalControllers;
	var <busyUntil;
	classvar <instance;

	*new {|pathToSounds|
		if(instance.isNil) { // run as a singleton
			^instance = super.newCopyArgs(pathToSounds).init;
		} { "There can be only one SLiCE!".warn; ^instance; };
	}

	init {
		MIDIClient.init;
		MIDIIn.connectAll;
		server = Server.default;
		serverOptions = server.options;
		this.setServerOptions(serverOptions);
		tempoClock = TempoClock.default;
		buffers = Dictionary[];
		fx = Dictionary[];
		midiInstruments = Dictionary[];
		cvInstruments = Dictionary[];
		externalControllers = Dictionary[];
		masterParams = Dictionary[];
		pathToSounds = pathToSounds;
		busyUntil = Array.fill(16, 0);  // keeps track of free midi voices
		currentlyLoadedSynthDefs = List[];
		reservedSynthControls = [ // \freq is reserved because it doesn't work with midi synths. Use \note or \degree instead!
			\in, \hwInBus, \out, \fxOut, \reverbOut, \buf, \freq, \pitch, \reply, \minAmp, \gate, \loop, \filter, \beatDur, \eventDur, \done;
		];

		server.waitForBoot{
			synthGroup = Group(server);
			fxGroup = Group.after(synthGroup);
			fxBus = Bus.audio(server, 2);
			masterBus = Bus.audio(server, 2);
			reverbBus = Bus.audio(server, 2);

			server.sync;

			// fill waveshaperbuffers
			waveshaperBuffers = [
				[1.0, 0.5, 0.33333333333333, 0.25, 0.2, 0.16666666666667, 0.14285714285714, 0.125],
				[0.33333333333333, 0.2, 0.14285714285714, 0.11111111111111, 0.5, 0.25, 0.16666666666667],
				[0.125, 0.33333333333333, 0.14285714285714, 0.5, 0.16666666666667, 1.0],
				[0.5, 1.0, 0.11111111111111, 0.125, 0.14285714285714],
				[0.33333333333333, 1.0, 0.125, 0.16666666666667],
				[0.25, 0.11111111111111, 0.2],
				[0.25, 0.2],
				[0.11111111111111]
			].collect{|c|
				Buffer.alloc(server, 1024, 1, {|buf| buf.chebyMsg(c)});
			};

			server.sync;

			SLiCE.synthFuncs.keysValuesDo{|key, val|
				SLiCE.buildSynthDefs(key, val[0], val[1]);
				currentlyLoadedSynthDefs.add(key);
			};

			SlcMod.buildSynthDefs;
			SlcSends.buildSynthDefs;
			SlcVSTi.buildSynthDefs;
			SlcVSTFx.buildSynthDefs;

			server.sync;

			SynthDef(\master, {|in, revIn|
				var sig, rev, input, reverbInput, satVal;
				input = In.ar(in, 2);
				reverbInput = In.ar(revIn, 2);
				rev = NHHall.ar(reverbInput,
					\revTime.kr(1.8).clip(0.1, inf),
					\revStereo.kr(0.5).clip(0.0, 1.0),
					\revLoFreq.kr(200).clip(20, 20000),
					\revLoRatio.kr(0.5).clip(0.0, 1.0),
					\revHiFreq.kr(4000).clip(20, 20000),
					\revHiRatio.kr(0.5).clip(0.0, 1.0),
					\revEarlyDiffusion.kr(0.5).clip(0.0, 1.0),
					\revLateDiffusion.kr(0.5).clip(0.0, 1.0),
					\revModRate.kr(0.2).clip(0.0, 1.0),
					\revModDepth.kr(0.3).clip(0.0, 1.0)
				);
				sig = input + rev;
				satVal = (\saturation.kr(1.0).lag(0.1)).clip(1.0, 99.0);
				sig = (sig * satVal).tanh / (satVal ** 0.6); // formula by James Harkins (satVal can't be 0!)
				Out.ar(0, Limiter.ar(sig));
			}).add;

			server.sync;

			masterSynth = Synth.after(fxGroup, \master, [\in, masterBus, \revIn, reverbBus]);

			server.sync;

			ServerTree.add({ this.prRestore }, server);
			if(pathToSounds.class == String) {this.loadSetup(pathToSounds)};
		};
	}

	setServerOptions {|aServerOptions|
		var o = aServerOptions, safetyClipThreshold;
		var memSize, numBuffers, numWireBufs, maxSynthDefs, numAudioBusChannels, numControlBusChannels;

		memSize = 2097152; // 2 GB
		numBuffers = 8192;
		numWireBufs = 32768;
		maxSynthDefs = 8192;
		numAudioBusChannels = 8192;
		numControlBusChannels = 131072;

		if(o.memSize < memSize) {o.memSize = memSize};
		if(o.numBuffers < numBuffers) {o.numBuffers = numBuffers};
		if(o.numWireBufs < numWireBufs) {o.numWireBufs = numWireBufs};
		if(o.maxSynthDefs < maxSynthDefs) {o.maxSynthDefs = maxSynthDefs};
		if(o.numAudioBusChannels < numAudioBusChannels) {o.numAudioBusChannels = numAudioBusChannels};
		if(o.numControlBusChannels < numControlBusChannels) {o.numControlBusChannels = numControlBusChannels};

		o.safetyClipThreshold = 1.0;
		o.loadDefs = false;

		^o;
	}

	bpm {|bpm = 126|
		tempoClock.tempo = bpm/60;
	}

	// setups assume a path to folder with 5 sub-folders: samples, midi, synths, fx, and crtrls.
	// those folders can contain several files and sub-folders, arranged how you like it.
	loadSetup {|path|
		var smp, mid, syn, fx, ctl;

		smp = (path +/+ "samples").withTrailingSlash;
		mid = (path +/+ "midi").withTrailingSlash;
		syn = (path +/+ "synths").withTrailingSlash;
		fx = (path +/+ "fx").withTrailingSlash;
		ctl = (path +/+ "ctrls").withTrailingSlash;

		PathName(smp).deepFiles.do{|f|
			var n, p = PathName(f.fullPath);
			if(p.folderName == "samples") {
				n = p.fileNameWithoutExtension.asSymbol
			} {
				n = (p.folderName +/+ p.fileNameWithoutExtension).asSymbol
			};
			this.addSound(n, p.fullPath);
		};

		PathName(mid).deepFiles.do{|f|
			var p = PathName(f.fullPath);

			if(p.extension == "scd") {
				p.fullPath.load;
			};
		};

		PathName(syn).deepFiles.do{|f|
			var p = PathName(f.fullPath);

			if(p.extension == "scd") {
				p.fullPath.load;
			};
		};

		PathName(fx).deepFiles.do{|f|
			var p = PathName(f.fullPath);

			if(p.extension == "scd") {
				p.fullPath.load;
			};
		};

		PathName(ctl).deepFiles.do{|f|
			var p = PathName(f.fullPath);

			if(p.extension == "scd") {
				p.fullPath.load;
			};
		};

		"".postln;
		"SLiCE running! Loaded the following sounds:".postln;
		this.listSounds;
	}

	*isAudioFile {|path|
		var pathName = PathName(path), sf = SoundFile.new, bool;
		var types = ["wav", "aif", "aiff", "flac"];

		if(
			pathName.isFile and:
			{ types.includesEqual(pathName.extension.toLower) } and:
			{ pathName.fileName.beginsWith(".").not }; // skips macOS "._" files
		) {
			if(sf.openRead(pathName.fullPath)) {
				sf.close;
				bool = true;
			};
		} {
			bool = false;
			//("Could not read: " ++ pathName).warn;
		};
		^bool;
	}

	addSound {|name, sound, format = \mono, hwInput, controllers|
		var n, c;
		// check for duplicate names
		var kind = this.soundKinds[name];
		var newKind = sound.class.switch(
			String, { \sample },
			Function, { \synth },
			MIDIEndPoint, { \midi },
			CVSynth, { \cv },
			SlcVSTi, { \vsti }
		);
		if(kind.notNil and: { newKind.notNil and: { kind != newKind } }) {
			("A" + kind + "called" + name.cs + "already exists. Use removeSound first.").warn;
			^this
		};

		sound.class.switch(
			String, {
				var path = PathName(sound);

				case(
					{SLiCE.isAudioFile(path.fullPath)},
					{
						n = name ? path.fileNameWithoutExtension.asSymbol;
						buffers[n] = Buffer.read(server, path.fullPath);
					},

					{path.isFolder},
					{
						path.entries.do{|file|
							if(SLiCE.isAudioFile(file.fullPath)) {
								if(name.notNil) {
									n = (name ++ "-" ++ file.fileNameWithoutExtension).asSymbol;
									buffers[n] = Buffer.read(server, file.fullPath);
								}{
									n = file.fileNameWithoutExtension.asSymbol;
									buffers[n] = Buffer.read(server, file.fullPath);
								};
							};
						};
					}
				);
			},

			Function, {
				// the passed in function have the following prependArgs:
				// freq, gate, atk, rel, buf, loop, beatDur, eventDur
				// add your own parameters using Named Control syntax
				SLiCE.buildSynthDefs(name, sound, format);
				currentlyLoadedSynthDefs.add(name); // not very safe! Should only happen if the above succeeded.
			},

			MIDIEndPoint, {
				if(midiInstruments[name].notNil) {
					if(midiInstruments[name][\hwInputSynth].notNil) {
						midiInstruments[name][\hwInputSynth].free;
					};
				};

				midiInstruments[name] = (
					midiOut: MIDIOut.newByName(sound.device, sound.name).latency_(server.latency),
					hwInput: hwInput,
					format: format,
					controllers: ()
				);

				if(controllers.isKindOf(Event)) {
					controllers.keysValuesDo{|k, v|
						midiInstruments[name][\controllers][k] = v;
					};
				};

				if(hwInput.isInteger) {
					this.prStartHwInput(name, midiInstruments[name]);
				} {
					"No hwInput set!".warn;
					"You can still send MIDI but the receiving synth is not routed through SLiCE.".warn;
				};
			},

			CVSynth, {
				if(cvInstruments[name].notNil) {
					if(cvInstruments[name][\hwInputSynth].notNil) {
						cvInstruments[name][\hwInputSynth].free;
					};
					if(cvInstruments[name][\cvSynth].notNil) {
						cvInstruments[name][\cvSynth].free;
					};
				};

				cvInstruments[name] = (
					cvSynth: sound,
					hwInput: hwInput,
					format: format,
					controllers: controllers
				);

				if(controllers.isKindOf(Event)) {
					controllers.keysValuesDo{|k, v|
						cvInstruments[name][\cvSynth].aux.put(k, v);
					};
				};

				cvInstruments[name][\cvSynth].server = this.server;
				cvInstruments[name][\cvSynth].start;

				if(hwInput.isInteger) {
					this.prStartHwInput(name, cvInstruments[name]);
				} {
					"No hwInput set!".warn;
					"You can still send CV but the receiving synth's output is not routed through SLiCE.".warn;
				};
			},

			SlcVSTi, {
				midiInstruments[name] !? { |old|
					if(old[\vstInstrument].notNil) { old[\vstInstrument].free } { old[\hwInputSynth] !? { |s| s.free } };
				};
				midiInstruments[name] = (vstInstrument: sound, controllers: (), format: \stereo);
				sound.start(name, this);
			},

			{
				"Sound must be either
• a valid path to a soundfile,
• a path to a folder of soundfiles, or,
• a synth function following the format:
{|freq, gate, atk, rel, buf, loop, ... additionalArgs ...|
SinOscFB.ar(freq, \\fb.kr(0), 0.2);
};
• a MIDIEndPoint representing a hardware synth, \stereo or \mono,
and the input channel index the synth is connected to.
• a CVSynth
• a SclVSTInstrument".postln;
			};
		);
	}

	removeSound { |name, prefix = true|
		var removed = List.new;

		// samples: the buffer with the name, and for a folder all the "name-file" buffers
		buffers.keys.asArray.do { |k|
			if(k == name or: { prefix and: { k.asString.find(name.asString ++ "-") == 0 } }) {
				buffers[k].free;
				buffers.removeAt(k);
				removed.add(k);
			};
		};

		// synth functions
		if(currentlyLoadedSynthDefs.includes(name)) {
			currentlyLoadedSynthDefs.remove(name);
			SynthDescLib.global.synthDescs.removeAt(name);
			server.sendMsg(\d_free, name);
			removed.add(name);
		};

		// hardware MIDI instruments and VST instruments
		midiInstruments[name] !? { |inst|
			if(inst[\vstInstrument].notNil) {
				inst[\vstInstrument].free;
			} {
				inst[\hwInputSynth] !? { |s| s.free };
				inst[\midiOut] !? { |m| 16.do { |ch| m.allNotesOff(ch) } };
			};
			midiInstruments.removeAt(name);
			removed.add(name);
		};

		// CV instruments
		cvInstruments[name] !? { |inst|
			inst[\hwInputSynth] !? { |s| s.free };
			inst[\cvSynth] !? { |s| s.free };
			cvInstruments.removeAt(name);
			removed.add(name);
		};

		if(removed.isEmpty) {
			("No sound called" + name.cs).warn
		} {
			("Removed:" + removed.asArray).postln
		};
	}

	addFx {|name, func|
		SlcFx.at(name) !? { |v| v.free };    // an old VST effect releases its plugin and fx[name]
		if(SlcFx.isFx(func)) {
			fx[name] !? { |old| old.free };
			func.start(name, this);
		} {
			{
				SLiCE.buildFx(name, func);
				server.sync;
				currentlyLoadedSynthDefs.add(name);
				fx[name] !? { |old| old.free };
				fx[name] = Synth(name, [\in, SlcSends.effectBus(name).index, \out, masterBus], fxGroup);
			}.fork;
		};
	}

	removeFx {|name|
		if(SlcFx.at(name).notNil) {
			SlcFx.at(name).free;      // also removes fx[name]
			SlcSends.removeEffect(name);
		} {
			fx[name].free;
			fx.removeAt(name);
			SlcSends.removeEffect(name);
			currentlyLoadedSynthDefs.remove(name);
			SynthDef.removeAt(name);
		};
	}

	addCtrl { |name, type, source, quant = 4|
		var old = externalControllers[name];
		var bus, freeInput;

		if([\midi, \osc, \cv, \cf].includes(type).not) {
			"Type must be either midi, osc, cv, or cf".warn;
			^nil
		};

		// a cantus firmus: source is the pattern, and has no bus
		if(type == \cf) {
			var player;
			old !? { old[\free].value };    // frees whatever was there, including a bus
			player = SlcCFPlayer(name, source, quant);
			externalControllers[name] = (
				type: \cf,
				cf: player,
				source: source,
				freeInput: { player.free },
				free: { player.free }
			);
			^player
		};

		// the others: source is an Event that describes the input
		if(source.isKindOf(Event).not) {
			"The controller needs an Event, for example (cc: 7, chan: 0)".warn;
			^nil
		};
		switch(type,
			\midi, { [\cc] },
			\osc,  { [\path, \func] },
			\cv,   { [\input] }
		).reject { |k| source[k].notNil }.do { |k|
			("A" + type + "controller needs the key" + k).warn;
			^nil
		};

		bus = old !? { old[\ctrlBus] } ?? { Bus.control(server, 1) };
		old !? { old[\freeInput].value };

		switch(type,
			\midi, {  // (cc:, chan:, func:, srcID:)
				var handler = source[\func] ? { |val| val / 127 };
				var func = MIDIFunc.cc({ |val, num, chan, src|
					var v = handler.value(val, num, chan, src);
					if(v.isNumber) { bus.set(v.clip(0, 1)) };
				}, source[\cc], source[\chan], source[\srcID]).permanent_(true);
				freeInput = { func.free };
			},
			\osc, {   // (path:, func:, port:, srcID:)
				var port = source[\port];
				var handler = source[\func];
				var func;

				if(port.notNil and: { thisProcess.openPorts.includes(port).not }) {
					thisProcess.openUDPPort(port)
				};

				func = OSCFunc({ |msg|
					var v = handler.value(msg);
					if(v.isNumber) { bus.set(v.clip(0, 1)) };
				}, source[\path], source[\srcID], port).permanent_(true);
				freeInput = { func.free };
			},
			\cv, {    // (input:, func:)
				var handler = source[\func] ? { |sig| sig.linlin(-1, 1, 0, 1) };
				var input = source[\input];
				var synth = {
					var sig = A2K.kr(SoundIn.ar(input));
					Out.kr(bus, handler.value(sig).clip(0, 1));
				}.play(server);
				freeInput = { synth.free };
			}
		);

		externalControllers[name] = (
			ctrlBus: bus,
			type: type,
			source: source,
			freeInput: freeInput,
			free: { freeInput.value; bus.free }
		);
	}

	removeCtrl { |name|
		externalControllers[name] !? { |c|
			c[\free].value;
			externalControllers.removeAt(name);
		};
	}

	calibrateCtrl { |name, dur = 10, margin = 0.02, curve = 0|
		var c = externalControllers[name];

		if(c.isNil or: { c[\type] != \cv }) {
			("calibrateCtrl only works for a \\cv controller:" + name.cs).warn;
		} {
			fork {
				var bus = Bus.control(server, 2);
				var source = c[\source];
				var synth, vals, lo, hi, span;

				("Calibrating" + name.cs + "- move the source over its whole range for" + dur + "seconds").postln;
				synth = {
					var sig = SoundIn.ar(source[\input]);
					var trig = Impulse.ar(0);    // reset at the start
					Out.kr(bus, [A2K.kr(RunningMin.ar(sig, trig)), A2K.kr(RunningMax.ar(sig, trig))]);
				}.play(server);
				dur.wait;
				vals = bus.getnSynchronous(2);
				synth.free;
				bus.free;

				lo = vals[0];
				hi = vals[1];
				if((hi - lo) < 0.001) {
					"No variation found on the input, the controller was not changed.".warn;
				} {
					span = hi - lo;
					lo = lo - (span * margin);
					hi = hi + (span * margin);
					this.addCtrl(name, \cv, source.copy.put(\func, { |sig|
						if(curve == 0) { sig.linlin(lo, hi, 0, 1) } { sig.lincurve(lo, hi, 0, 1, curve) }
					}));
					("Calibrated" + name.cs ++ ": input" + lo.round(0.001) + "to" + hi.round(0.001)).postln;
				};
			};
		};
	}

	vsti { |name|
		^midiInstruments[name] !? { |inst| inst[\vstInstrument] }
	}

	vstFx { |name|
		^SlcVSTFx.at(name)
	}

	extFx { |name|
		^SlcExternalFx.at(name)
	}

	cf { |name|
		^SlcCFPlayer.at(name)
	}

	// ---- the names as data (for scripts and later for completion) ----

	// name -> kind: \sample, \synth, \vsti, \midi or \cv
	soundKinds {
		var kinds = IdentityDictionary.new;

		buffers.keysDo { |name| kinds[name] = \sample };
		currentlyLoadedSynthDefs.do { |name|
			if([\samplePlayerMono, \samplePlayerStereo, \hwInputMono, \hwInputStereo].includes(name).not) {
				kinds[name] = \synth;
			};
		};
		midiInstruments.keysValuesDo { |name, inst|
			kinds[name] = if(inst[\vstInstrument].notNil) { \vsti } { \midi };
		};
		cvInstruments.keysDo { |name| kinds[name] = \cv };

		^kinds
	}

	soundNames {
		^this.soundKinds.keys.asArray.sort { |a, b| a.asString <= b.asString }
	}

	// name -> \synth, \vst or \external
	fxKinds {
		var kinds = IdentityDictionary.new;

		fx.keysDo { |name|
			var obj = SlcFx.at(name);
			kinds[name] = case
			{ obj.isKindOf(SlcVSTFx) } { \vst }
			{ obj.isKindOf(SlcExternalFx) } { \external }
			{ \synth };
		};

		^kinds
	}

	// the names are also the event keys that set the send level
	fxNames {
		^fx.keys.asArray.sort { |a, b| a.asString <= b.asString }
	}

	// name -> (type: \midi, \osc, \cv or \cf, info: a short text)
	ctrlInfo {
		var infos = IdentityDictionary.new;

		externalControllers.keysValuesDo { |name, c|
			var src = c[\source];
			var info = switch(c[\type],
				\midi, { "cc" + src[\cc] + "chan" + (src[\chan] ? "any") },
				\osc,  { src[\path].asString ++ if(src[\port].notNil) { " port" + src[\port] } { "" } },
				\cv,   { "input" + src[\input] },
				\cf,   { if(c[\cf].isPlaying) { "playing" } { "stopped" } },
				{ "" }
			);
			infos[name] = (type: c[\type], info: info);
		};

		^infos
	}

	ctrlNames {
		^externalControllers.keys.asArray.sort { |a, b| a.asString <= b.asString }
	}

	// The keys of a sound, sorted, or nil if there is no sound with the name.
	// match: only keys that contain this text (ignoring upper and lower case)
	paramNames { |name, match|
		var desc, inst, keys;

		desc = SynthDescLib.global[name];
		if(desc.isNil and: { buffers[name].notNil }) {
			desc = SynthDescLib.global[
				if(buffers[name].numChannels == 1) { \samplePlayerMono } { \samplePlayerStereo }
			];
		};

		inst = midiInstruments[name] ?? { cvInstruments[name] };
		if(desc.isNil and: { inst.notNil }) {
			if(inst[\vstInstrument].notNil) {
				// the parameters of the plugin, and the keys for programs and presets
				keys = inst[\vstInstrument].params.keys.asArray ++ [\vstProgram, \vstPreset];
			} {
				desc = SynthDescLib.global[if(inst[\format] == \mono) { \hwInputMono } { \hwInputStereo }];
			};
		};

		if(keys.isNil) {
			if(desc.isNil) { ^nil };
			keys = desc.controlDict.keys.asArray.reject { |k| reservedSynthControls.includes(k) };
		};

		if(match.notNil) {
			keys = keys.select { |k| k.asString.toLower.find(match.asString.toLower).notNil };
		};

		^keys.sort { |a, b| a.asString <= b.asString }
	}

	// all the names at once, for one call from an editor
	completionData {
		^(
			sounds: this.soundNames,
			fx: this.fxNames,
			ctrls: this.ctrlNames
		)
	}

	// ---- printing ----

	listSounds {
		var kinds = this.soundKinds;

		this.soundNames.do { |name|
			if(kinds[name] == \vsti) {
				("\% (vsti: %)").format(name, midiInstruments[name][\vstInstrument].plugin).postln;
			} {
				("\% (%)").format(name, kinds[name]).postln;
			};
		};
	}

	listFx {
		var kinds = this.fxKinds;

		this.fxNames.do { |name| ("\% (%)").format(name, kinds[name]).postln };
		"An effect is used with an event key of the same name: the send level.".postln;
	}

	listCtrls {
		var infos = this.ctrlInfo;

		this.ctrlNames.do { |name|
			("\% (%) %").format(name, infos[name][\type], infos[name][\info]).postln;
		};
	}

	listParams { |name, match|
		var keys = this.paramNames(name, match);

		if(keys.isNil) {
			("No sound called" + name.cs).warn;
		} {
			keys.clump(5).do { |row| row.collect(_.asString).join("   ").postln };
			if(match.isNil and: { fx.notEmpty }) {
				("effect sends:" + this.fxNames).postln;
			};
		};
	}

	master {|par, val|
		masterParams[par] = val;
		server.bind{masterSynth.set(par, val)};
	}

	prStartHwInput { |name, inst|
		if(inst[\vstInstrument].notNil) {
			inst[\vstInstrument].start(name, this)
		} {
			if(inst[\hwInput].isInteger) {
				inst[\hwInputSynth] = Synth(
					if(inst[\format] == \mono) { \hwInputMono } { \hwInputStereo },
					[
						\hwInBus, inst[\hwInput],
						//\fxOut, SlcSends.instrumentBus(name),
						\fxOut, SlcSends.instrumentBus(name).index,
						\out, masterBus,
						\reverbOut, reverbBus,
						\amp, 1.0,
						\done, 0
					],
					synthGroup
				);
			};
		};
	}

	// Cmd-. frees all nodes, but not buses, buffers or SynthDefs,
	// so only the nodes have to be made again
	prRestore {
		fork {
			SlcSends.reset;

			synthGroup = Group(server);
			fxGroup = Group.after(synthGroup);
			server.sync;

			masterSynth = Synth.after(fxGroup, \master,
				[\in, masterBus, \revIn, reverbBus] ++ masterParams.getPairs
			);

			fx.keys.do { |name|
				if(SlcFx.at(name).notNil) {
					SlcFx.at(name).start(name, this);   // reopens the plugin
				} {
					fx[name] = Synth(name, [\in, SlcSends.effectBus(name), \out, masterBus], fxGroup);
				};
			};

			midiInstruments.keys.do { |name|
				this.prStartHwInput(name, midiInstruments[name]);
			};

			cvInstruments.keys.do { |name|
				var inst = cvInstruments[name];
				inst[\cvSynth].server = server;
				inst[\cvSynth].start;
				this.prStartHwInput(name, inst);
			};

			externalControllers.keys.do { |name|
				var c = externalControllers[name];
				if(c[\type] == \cv) {
					c[\freeInput] = {}; // the old synth is already gone
					this.addCtrl(name, \cv, c[\source]);
				};
			};

			server.sync;
			"SLiCE restored after cmd-period.".postln;
		};
	}

	*synthFuncs {
		// these are the default synthDef functions to be loaded at startup
		// add your own on the fly using the addSound method or add them here
		^(
			sine: [
				{|freq, gate, atk, rel, buf, loop|
					SinOsc.ar(freq + SinOsc.ar(\fmFreq.kr(0), 0, \fmAmt.kr(0)), 0, 0.2);
				},
				\mono
			],

			saw: [
				{|freq, gate, atk, rel, buf, loop|
					Saw.ar(freq + SinOsc.ar(\fmFreq.kr(3), 0, \fmAmt.kr(0)), 0.2);
				}, \mono
			],

			pulse: [
				{|freq, gate, atk, rel, buf, loop|
					Pulse.ar(
						freq + SinOsc.ar(\fmFreq.kr(3), 0, \fmAmt.kr(0)),
						\pulseWidth.kr(0.5).clip(0.01, 0.99),
						0.2
					);
				}, \mono
			],

			triangle: [
				{|freq, gate, atk, rel, buf, loop|
					VarSaw.ar(freq + SinOsc.ar(\fmFreq.kr(3), 0, \fmAmt.kr(0)),
						0.0,
						\pulseWidth.kr(0.5).clip(0.01, 0.99),
						0.2
					);
				}, \mono
			],

			whiteNoise: [
				{|freq, gate, atk, rel, buf, loop|
					WhiteNoise.ar(0.2);
				},
				\mono
			],

			pinkNoise: [
				{|freq, gate, atk, rel, buf, loop|
					PinkNoise.ar(0.2);
				},
				\mono
			],

			brownNoise: [
				{|freq, gate, atk, rel, buf, loop|
					BrownNoise.ar(0.2);
				},
				\mono
			],

			samplePlayerMono: [
				{|freq, gate, atk, rel, buf, loop|
					var sig, r = (freq.cpsmidi - 60).midiratio * BufRateScale.kr(buf);
					var reverse = \reverse.kr(0);

					sig = PlayBuf.ar(
						1,
						buf,
						Select.ar(reverse, [r, r * -1]),
						startPos: (BufFrames.kr(buf)-2) * reverse,
						loop: loop
					);
					sig;
				}, \mono
			],

			samplePlayerStereo: [
				{|freq, gate, atk, rel, buf, loop|
					var sig, r = (freq.cpsmidi - 60).midiratio * BufRateScale.kr(buf);
					var reverse = \reverse.kr(0);

					sig = PlayBuf.ar(
						2,
						buf,
						Select.ar(reverse, [r, r * -1]),
						startPos: (BufFrames.kr(buf)-2) * reverse,
						loop: loop
					);
					sig;
				}, \stereo
			],

			hwInputStereo: [
				{|freq, gate, atk, rel, buf, loop|
					var sig, in = \hwInBus.kr(0);
					sig = SoundIn.ar([in, in+1]);
					sig = FreqShift.ar(sig, freq.clip(0.0, 20000.0));
				}, \stereo
			],

			hwInputMono: [
				{|freq, gate, atk, rel, buf, loop|
					var sig, in = \hwInBus.kr(0);
					sig = SoundIn.ar([in]);
					sig = FreqShift.ar(sig, freq.clip(0.0, 20000.0));
				}, \mono
			],

			/*vsti: [
				{|freq, gate, atk, rel, buf, loop|
					VSTPlugin.ar(nil, 2);
				}, \stereo
			],*/
		);
	}

	*buildSynthDefs {|name, func, format = \mono|
		// the SynthDef to wrap other generating functions in
		SynthDef(name, {
			arg out, fxOut, reverbOut, buf, freq, gate = 1, pan, amp, atk = 0, rel = 0.9, loop = 0,
			filter = 1, lpf = 16000, lpr = 0.1, hpf = 20, hpr = 0.1, saturation = 1.0,
			reverb = 0.0, delTime = 0.5, delFbTime = 3, delay = 0,
			vibrato = 0, vibratoRate = 6, tremolo = 0, tremoloRate = 4, beatDur = 1, eventDur = 1,
			shaper = 0, shaperBufA, shaperBufB, shaperMorph = 0, shaperWarp = 1, done = 2;
			// note: the beatDur and eventDur should be reported by a function in the pattern!

			var g = gate, f = freq, a = atk, r = rel, b = buf, l = loop;
			var env, sig, pannedOut, satVal, ws;

			env = EnvGen.ar(Env.asr(atk, 1, rel), gate + Impulse.kr(0));

			// handle the doneAction separately due to the delay
			Line.kr(0, 1, beatDur * (eventDur + delTime + delFbTime), doneAction: done);

			// vibrato / freq modulation
			f = (f + SinOsc.ar(vibratoRate * beatDur.reciprocal, 0, vibrato)).clip(20.0, 20000.0);

			// wrap function in here -----------------------------------------------------
			sig = SynthDef.wrap(func,
				[\ar, \kr, \kr, \kr, \kr, \kr, \kr, \kr],
				[f, g, a, r, b, l, beatDur, eventDur]
			);
			// ---------------------------------------------------------------------------

			// tremolo / amplitude modulation
			sig = sig * XFade2.ar(
				DC.ar(1.0),
				SinOsc.ar(tremoloRate * beatDur.reciprocal).unipolar(tremolo.clip(0.0, 1.0)),
				(tremolo * 2) - 1
			);

			// waveshaping
			ws = XFade2.ar(
				Shaper.ar(shaperBufA, sig * shaperWarp.clip(1.0, 20.0)),
				Shaper.ar(shaperBufB, sig * shaperWarp.clip(1.0, 20.0)),
				shaperMorph.clip(-1.0, 1.0)
			);
			ws = LeakDC.ar(ws);
			sig = XFade2.ar(sig, ws, (shaper.clip(0.0, 1.0) * 2) - 1);

			// handle mono or stereo panning
			switch(format,
				\mono, {pannedOut = Pan2.ar(sig, pan)},
				\stereo, {
					pannedOut = Pan2.ar(
						sig[0],
						pan.linlin(0, 1, -1, 1 )
					) + Pan2.ar(
						sig[1],
						pan.linlin(-1, 0, -1, 1)
					)
				}
			);
			sig = pannedOut;

			// DJ style filter (hipass going into lopass)
			sig = Select.ar(filter, [
				sig,
				RLPF.ar(
					RHPF.ar(
						sig,
						(hpf.lag(0.01)).clip(20, 20000),
						(hpr.lag(0.01)).clip(0.0001, 1.0)
					),
					(lpf.lag(0.01)).clip(20, 20000),
					(lpr.lag(0.01)).clip(0.0001, 1.0)
				)
			]);

			// beat synced delay
			sig = XFade2.ar(
				sig,
				CombN.ar(
					sig,
					4,
					(beatDur * delTime).clip(0.001, 4),
					(beatDur * delFbTime).clip(0.0, inf)
			), delay.linlin(0, 1, -1, 1));

			// saturation
			satVal = (saturation.lag(0.1)).clip(1.0, 99.0);
			sig = (sig * satVal).tanh / (satVal ** 0.6); // formula by James Harkins (satVal can't be 0!)

			sig = sig * amp.clip(0.0, 1.0) * env;

			Out.ar(out, sig);
			Out.ar(fxOut, sig);
			Out.ar(reverbOut, sig * reverb.clip(0.0, 1.0));
		}).add;
	}

	*buildFx {|name, func|
		SynthDef(name, {|in, out|
			var input = LeakDC.ar(In.ar(in, 2));
			var sig = SynthDef.wrap(func, [\ar], [input]);
			sig = Sanitize.ar(sig);
			Out.ar(out, sig);
		}).add;
	}
}