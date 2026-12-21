SLiCE {
	var pathToSounds;
	var <server, serverOptions, tempoClock;
	var synthGroup, fxGroup, masterBus, reverbBus, masterSynth, buffers;
	var waveshaperBuffers, fx, fxBus;
	var currentlyLoadedSynthDefs, <midiInstruments, <cvInstruments, usedNames, reservedSynthControls;
	var <externalControllers;
	var busyUntil;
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
		pathToSounds = pathToSounds;
		busyUntil = Array.fill(16, 0);  // keeps track of free midi voices
		currentlyLoadedSynthDefs = List[];
		usedNames = List[];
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

			if(pathToSounds.class == String) {this.loadSetup(pathToSounds)};

			server.sync;

			// a MIDI event type that can play mictrotonally using pitch bend
			Event.addEventType(\bendMidi, {
				var freqs, amps, sustains, numVoices, channels, range, tail;
				SlcMod.sync(currentEnvironment);

				if(currentEnvironment.isRest.not) {
					freqs = ~detunedFreq.value.asArray; // includes scale, tuning, root etc.
					amps = ~amp.value.asArray;
					sustains = ~sustain.value.asArray;
					numVoices = ~numVoices ? 1; // the number of channels should correspond to the number of voices
					channels = Array.series(numVoices);
					range = ~bendRange ? 1; // semitones; MUST match the synth
					tail = ~tail ? 0.5; // release time in seconds

					currentEnvironment[\channels] = channels;
					currentEnvironment[\bendRange] = range;

					freqs.do { |freq, i|
						var common;
						var exact = freq.cpsmidi;
						var note = exact.round.asInteger;
						var bend = ((exact - note) / range * 8192 + 8192).round.asInteger.clip(0, 16383);
						var sus = sustains.wrapAt(i);
						// pick the channel that has been free longest (or will be free first)
						var chan = channels.minItem {|c| busyUntil[c]};

						common = (
							type: \midi, midiout: midiInstruments[~sound][\midiOut], chan: chan,
							lag: ~lag + (i * ~strum), timingOffset: ~timingOffset
						);

						busyUntil[chan] = thisThread.seconds
						+ (sus / thisThread.clock.tempo) + tail;

						common.copy.putAll((midicmd: \bend, val: bend)).play;

						common.copy.putAll((
							midicmd: \noteOn,
							// the small offset prevents e.g. 59.99999 truncating to 59
							freq: (note + 0.0001).midicps,
							amp: amps.wrapAt(i),
							sustain: sus
						)).play;
					};

					if(midiInstruments[~sound][\controllers].isKindOf(Event)) {
						midiInstruments[~sound][\controllers].keysValuesDo{|k, v|
							SlcMod.midiMod(currentEnvironment, k, v);
						};
					};
				};
			});

			Event.addParentType(\note, (
				finish: {
					SlcMod.sync(currentEnvironment);
					currentEnvironment[\prob] = ~prob ? 1.0;
					currentEnvironment[\group] = synthGroup;
					currentEnvironment[\out] = masterBus;
					currentEnvironment[\fxOut] = fxBus;
					currentEnvironment[\reverbOut] = reverbBus;
					currentEnvironment[\beatDur] = { tempoClock.beatDur };
					currentEnvironment[\eventDur] = ~dur ? 1.0;

					if(~shaperBufA.notNil) {
						currentEnvironment[\shaperBufA] = waveshaperBuffers[~shaperBufA % waveshaperBuffers.size];
					} {
						currentEnvironment[\shaperBufA] = waveshaperBuffers[0];
					};
					if(~shaperBufB.notNil) {
						currentEnvironment[\shaperBufB] = waveshaperBuffers[~shaperBufB % waveshaperBuffers.size];
					} {
						currentEnvironment[\shaperBufB] = waveshaperBuffers[1];
					};

					// check probability and select sounds if true, else \rest
					if([\note, \rest].wchoose(
						[currentEnvironment[\prob], 1 - currentEnvironment[\prob]]) == \note
					) {
						var snd;
						snd = buffers[~sound] ? SynthDescLib.global[~sound] ? midiInstruments[~sound] ?? {if(cvInstruments[~sound].notNil) {cvInstruments[~sound][\cvSynth]}};

						switch(snd.class,
							Buffer, {
								var usedSynthControls;

								// set the \buf key
								currentEnvironment[\buf] = buffers[~sound].bufnum;

								// check numChannels and select \instrument
								case { buffers[~sound].numChannels == 1 } {
									currentEnvironment[\instrument] = \samplePlayerMono
								};
								case { buffers[~sound].numChannels == 2 } {
									currentEnvironment[\instrument] = \samplePlayerStereo
								};

								// pipe modulators into all relevant parameters
								usedSynthControls = SynthDescLib.global[currentEnvironment[\instrument]].controlDict;
								usedSynthControls.keysValuesDo{|k, v|
									if(reservedSynthControls.includes(k).not) {
										currentEnvironment[k] = SlcMod.synthMod(currentEnvironment, k, v.defaultValue);
									}
								};
							},

							SynthDesc, {
								var usedSynthControls;

								// set the \instrument directly
								currentEnvironment[\instrument] = ~sound;

								// pipe modulators into all relevant parameters
								usedSynthControls = SynthDescLib.global[currentEnvironment[\instrument]].controlDict;
								usedSynthControls.keysValuesDo{|k, v|
									if(reservedSynthControls.includes(k).not) {
										currentEnvironment[k] = SlcMod.synthMod(currentEnvironment, k, v.defaultValue);
									}
								};
							},

							Event, {
								currentEnvironment[\type] = \bendMidi;

								// pipe modulators into all relevant parameters for the already running input synth
								server.bind{midiInstruments[~sound][\hwInputSynth].set(
									\beatDur, currentEnvironment[\beatDur],
									\eventDur, currentEnvironment[\eventDur],
									\pan, SlcMod.synthMod(currentEnvironment, \pan, 0),
									\lpf, SlcMod.synthMod(currentEnvironment, \lpf, 16000),
									\lpr, SlcMod.synthMod(currentEnvironment, \lpr, 0.1),
									\hpf, SlcMod.synthMod(currentEnvironment, \hpf, 20),
									\hpr, SlcMod.synthMod(currentEnvironment, \hpr, 0.1),
									\saturation, SlcMod.synthMod(currentEnvironment, \saturation, 1.0),
									\reverb, SlcMod.synthMod(currentEnvironment, \reverb, 0.0),
									\delTime, SlcMod.synthMod(currentEnvironment, \delTime, 0.5),
									\delFbTime, SlcMod.synthMod(currentEnvironment, \delFbTime, 3),
									\delay, SlcMod.synthMod(currentEnvironment, \delay, 0.0),
									\vibrato, SlcMod.synthMod(currentEnvironment, \vibrato, 0.0),
									\vibratoRate, SlcMod.synthMod(currentEnvironment, \vibratoRate, 6.0),
									\tremolo, SlcMod.synthMod(currentEnvironment, \tremolo, 0.0),
									\tremoloRate, SlcMod.synthMod(currentEnvironment, \tremoloRate, 4.0),
									\shaper, SlcMod.synthMod(currentEnvironment, \shaper, 0.0),
									\shaperBufA, currentEnvironment[\shaperBufA],
									\shaperBufB, currentEnvironment[\shaperBufB],
									\shaperMorph, SlcMod.synthMod(currentEnvironment, \shaperMorph, 0.0),
									\shaperWarp, SlcMod.synthMod(currentEnvironment, \shaperWarp, 1.0)
								)};
							},

							CVSynth, {
								var usedSynthControls;
								currentEnvironment[\type] = \cv;
								currentEnvironment[\cvsynth] = cvInstruments[~sound][\cvSynth];

								// pipe modulators into all relevant parameters
								usedSynthControls = SynthDescLib.global[currentEnvironment[\cvsynth].defName].controlDict;
								usedSynthControls.keysValuesDo{|k, v|
									if(reservedSynthControls.includes(k).not) {
										currentEnvironment[k] = SlcMod.synthMod(currentEnvironment, k, v.defaultValue);
									}
								};

								// pipe modulators into all relevant parameters for the already running input synth
								server.bind{cvInstruments[~sound][\hwInputSynth].set(
									\beatDur, currentEnvironment[\beatDur],
									\eventDur, currentEnvironment[\eventDur],
									\pan, SlcMod.synthMod(currentEnvironment, \pan, 0),
									\lpf, SlcMod.synthMod(currentEnvironment, \lpf, 16000),
									\lpr, SlcMod.synthMod(currentEnvironment, \lpr, 0.1),
									\hpf, SlcMod.synthMod(currentEnvironment, \hpf, 20),
									\hpr, SlcMod.synthMod(currentEnvironment, \hpr, 0.1),
									\saturation, SlcMod.synthMod(currentEnvironment, \saturation, 1.0),
									\reverb, SlcMod.synthMod(currentEnvironment, \reverb, 0.0),
									\delTime, SlcMod.synthMod(currentEnvironment, \delTime, 0.5),
									\delFbTime, SlcMod.synthMod(currentEnvironment, \delFbTime, 3),
									\delay, SlcMod.synthMod(currentEnvironment, \delay, 0.0),
									\vibrato, SlcMod.synthMod(currentEnvironment, \vibrato, 0.0),
									\vibratoRate, SlcMod.synthMod(currentEnvironment, \vibratoRate, 6.0),
									\tremolo, SlcMod.synthMod(currentEnvironment, \tremolo, 0.0),
									\tremoloRate, SlcMod.synthMod(currentEnvironment, \tremoloRate, 4.0),
									\shaper, SlcMod.synthMod(currentEnvironment, \shaper, 0.0),
									\shaperBufA, currentEnvironment[\shaperBufA],
									\shaperBufB, currentEnvironment[\shaperBufB],
									\shaperMorph, SlcMod.synthMod(currentEnvironment, \shaperMorph, 0.0),
									\shaperWarp, SlcMod.synthMod(currentEnvironment, \shaperWarp, 1.0)
								)};
							},

							// if nothing matches set \type to \rest
							{
								currentEnvironment[\type] = \rest
							}
						);

						// check for matching fx parameters and set them
						fx.keysValuesDo{|k, synth|
							var def = SynthDescLib.global[synth.defName], usedFxControls;
							if(def.notNil) {
								usedFxControls = def.controlDict;
								usedFxControls.keysValuesDo{|par, val|
									if(reservedSynthControls.includes(par).not) {
										currentEnvironment[par] = SlcMod.synthMod(currentEnvironment, par, val.defaultValue);
										server.bind{synth.set(par, currentEnvironment[par])};
									};
								};
							};
						};

						if(~type == \midi or: {~type == \bendMidi}) {
							~amp = (~amp.value * (~midiAmpScale ? 2.0)).clip(0, 1);
						};
						// sub-divides the duration of the event according to the \div key
						// can also apply an envelope to the divisions
						SLiCE.prSubDivide(currentEnvironment); // doesn't work on MIDI instruments!
					} { currentEnvironment[\type] = \rest };
				}
			));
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
		//var sf = SoundFile.new, sfTypes = ["wav", "aif", "aiff"];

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
					controllers: ()
				);

				if(controllers.isKindOf(Event)) {
					controllers.keysValuesDo{|k, v|
						midiInstruments[name][\controllers][k] = v;
					};
				};

				if(hwInput.isInteger) {
					if(format == \mono) {
						midiInstruments[name][\hwInputSynth] = Synth(\hwInputMono, [
							\hwInBus, midiInstruments[name][\hwInput],
							\fxOut, fxBus,
							\out, masterBus,
							\reverbOut, reverbBus,
							\amp, 1.0,
							\done, 0
						], synthGroup);
					} {
						midiInstruments[name][\hwInputSynth] = Synth(\hwInputStereo, [
							\hwInBus, midiInstruments[name][\hwInput],
							\fxOut, fxBus,
							\out, masterBus,
							\reverbOut, reverbBus,
							\amp, 1.0,
							\done, 0
						], synthGroup);
					};
				}{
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
					if(format == \mono) {
						cvInstruments[name][\hwInputSynth] = Synth(\hwInputMono, [
							\hwInBus, cvInstruments[name][\hwInput],
							\fxOut, fxBus,
							\out, masterBus,
							\reverbOut, reverbBus,
							\amp, 1.0,
							\done, 0
						], synthGroup);
					} {
						cvInstruments[name][\hwInputSynth] = Synth(\hwInputStereo, [
							\hwInBus, cvInstruments[name][\hwInput],
							\fxOut, fxBus,
							\out, masterBus,
							\reverbOut, reverbBus,
							\amp, 1.0,
							\done, 0
						], synthGroup);
					};
				}{
					"No hwInput set!".warn;
					"You can still send CV but the receiving synth's output is not routed through SLiCE.".warn;
				};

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
• a CVSynth".postln;
			};
		);
	}

	removeSound {|name|

	}

	addFx {|name, func|
		{
			SLiCE.buildFx(name, func);
			server.sync;
			currentlyLoadedSynthDefs.add(name); // not very safe! Should only happen if the above succeeded.
			fx[name] = Synth(name, [\in, fxBus, \out, masterBus], fxGroup);
		}.fork;
	}

	removeFx {|name|
		fx[name].free;
		currentlyLoadedSynthDefs.remove(name);
		SynthDef.removeAt(name);
	}

	addCtrl { |name, type, msgArray|
		var old = externalControllers[name];
		var bus = old !? { old[\ctrlBus] } ?? { Bus.control(server, 1) };
		var freeInput;

		if([\midi, \osc, \cv].includes(type).not) {
			"Type must be either midi, osc, or cv".warn;
			^nil
		};

		old !? { old[\freeInput].value };

		switch(type,
			\midi, {  // msgArray: [ccNum, chan]
				var func = MIDIFunc.cc({ |val| bus.set(val / 127) }, msgArray[0], msgArray[1]);
				freeInput = { func.free };
			},
			\osc, {   // msgArray: [path, inLo, inHi]
				var lo = msgArray[1] ? 0, hi = msgArray[2] ? 1;
				var func = OSCFunc({ |msg| bus.set(msg[1].linlin(lo, hi, 0, 1)) }, msgArray[0]);
				freeInput = { func.free };
			},
			\cv, {    // msgArray: [soundcardInput, inLo, inHi]
				var lo = msgArray[1] ? -1, hi = msgArray[2] ? 1;
				var synth = {
					var sig = A2K.kr(SoundIn.ar(msgArray[0]));
					Out.kr(bus, sig.linlin(lo, hi, 0, 1).clip(0, 1));
				}.play(server);
				freeInput = { synth.free };
			}
		);

		externalControllers[name] = (
			ctrlBus: bus,
			type: type,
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

	listSounds {
		buffers.keysDo{|name|
			usedNames.add(name);
			("\% (sample)").format(name).postln;
		};

		currentlyLoadedSynthDefs.do{|name|
			usedNames.add(name);
			if(name != \samplePlayerMono
				and: {name != \samplePlayerStereo}
				and: {name != \hwInputMono}
				and: {name != \hwInputStereo}) {
				("\% (synth)").format(name).postln;
			};
		};

		midiInstruments.keysDo{|name|
			usedNames.add(name);
			("\% (midi)").format(name).postln;
		};

		cvInstruments.keysDo{|name|
			usedNames.add(name);
			("\% (cv)").format(name).postln;
		};
	}

	checkNames {
		buffers.keysDo{|name|
			usedNames.add(name);
		};

		currentlyLoadedSynthDefs.do{|name|
			usedNames.add(name);
		};

		midiInstruments.keysDo{|name|
			usedNames.add(name);
		};
		^usedNames;
	}

	master {|par, val|
		server.bind{masterSynth.set(par, val)};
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

			\hwInputStereo: [
				{|freq, gate, atk, rel, buf, loop|
					var sig, in = \hwInBus.kr(0);
					sig = SoundIn.ar([in, in+1]);
					sig = FreqShift.ar(sig, freq.clip(0.0, 20000.0));
				}, \stereo
			],

			\hwInputMono: [
				{|freq, gate, atk, rel, buf, loop|
					var sig, in = \hwInBus.kr(0);
					sig = SoundIn.ar([in]);
					sig = FreqShift.ar(sig, freq.clip(0.0, 20000.0));
				}, \mono
			]
		);
	}

	*prSubDivide {|envir|
		var div = envir[\div] ? 1;
		var env = envir[\divEnv].value;
		var step, proto, amp, level;
		var clock = thisThread.clock;

		if(env.isNumber) { env = [1, env] };
		if(env.isArray) {
			env = Env(env, 1 ! (env.size - 1), envir[\divCurve] ? \lin);
		};

		if(div > 1) {
			envir[\delta] = envir.delta;
			step = envir[\dur] * envir[\stretch] / div;
			envir[\dur] = envir[\dur] / div;

			proto = envir.copy;
			proto[\finish] = {};

			if(env.notNil) {
				amp = envir.use{ ~amp.value };
				level = {|i| amp * env.at(i / (div - 1) * env.duration)};
				envir[\amp] = level.(0);
			};

			(div - 1).do { |i|
				var ev = proto.copy;
				if(env.notNil) { ev[\amp] = level.(i + 1) };
				clock.sched(step * (i + 1), { ev.play; nil });
			};
		};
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
			f = f + SinOsc.ar(vibratoRate * beatDur.reciprocal, 0, vibrato);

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

			var input, sig;

			input = LeakDC.ar(In.ar(in, 2)) * name.kr(0).clip(0.0, 1.0);

			sig = SynthDef.wrap(func, [\ar], [input]);

			Out.ar(out, sig);
		}).add;
	}
}