/*
Slc(key, ...args)   defines a Pdef from Pbind args and returns it.
Slc(key)            returns a handle to an existing pattern (no redefinition).

Events with \manual, true wait for a trigger before they are played. All
other events are played as usual:

  Slc(\a, \manual, true, \note, Pseq([0, 3, 5], inf), \dur, 0.25).play;
  Slc(\a).next;      // play the next event

\manual can also be a pattern, e.g. Pseq([true, false, false], inf), so that
only some events wait. This also makes it easy to follow another pattern:

  Slc(\b, \dur, 0.25, \x, Pfunc { Slc(\a).next; 0 }).play(quant: 4);

Waiting is done by yielding short rests until a trigger has arrived, so a
trigger is acted on within Slc.pollDur beats. Use a power of two fraction of
a beat (the default is 1/64) so that the checks line up with the beat grid.

Timing: after an event, the next one follows after dur as in any pattern. The
exception is a manual event that is followed by another manual event. It
doesn't hold back the next one, which waits for its trigger anyway, so a fast
series of triggers isn't limited by dur. Set \delta in an event to override.

At most Slc.maxPending triggers are kept (default 1), so triggers sent while
the pattern wasn't playing can't cause a burst. A trigger that comes in
before a manual event is due is kept for it, which is also what lets the first
event of a pattern play when the trigger arrives at the very moment it starts.
Slc.stop and a handle's stop and clear empty the queue.

Values can be sent along with a trigger. They replace the keys of the event
that the trigger lets through, so a pattern can be played from outside:

  Slc(\a, \manual, true, \dur, 0.25).play;
  MIDIdef.noteOn(\step, { |val, num| Slc(\a).next((note: num, amp: val / 127)) });

If more triggers than Slc.maxPending are waiting, the oldest are dropped, so
that the values that are used are the latest ones.

Values that are sent together, such as the notes of a chord, can be collected
into one event. Set Slc.gather to the time in seconds that is allowed between
them, for example 0.01. The first trigger then waits that long, and the values
of all triggers that came in during that time are merged: note: 60, note: 64
and note: 67 become note: [60, 64, 67], and the other keys likewise. Slc.maxPending
must be at least the size of the biggest chord. With the default 0 each
trigger lets one event through.

Events:
Slc also defines the \bendMidi event type and the parent event type \slcNote
(see installEvents), which Slc patterns have as their \type. Other patterns, and
the \note type, are left as they are. The events are installed at startup, and can be reinstalled
while developing with Slc.installEvents. They get everything they need from
SLiCE.instance when an event is played.
*/

Slc {
	classvar <>pollDur = 0.015625; // beats between checks for a trigger (1/64)
	classvar <>maxPending = 1;     // most triggers that can be waiting
	classvar <>gather = 0;         // seconds to collect values that are sent together (0: off)
	classvar <pending;             // key -> List with an entry [values or nil, time] for each unused trigger

	var <key;

	*initClass {
		pending = IdentityDictionary.new;
		StartUp.add { this.installEvents };
		CmdPeriod.add(this);
	}

	// Cmd-. stops all patterns, so waiting triggers are out of date
	*cmdPeriod {
		pending.clear;
	}

	*new { |key ...args|
		key = key.asSymbol;

		// no pattern given: a handle for triggering an existing one
		if(args.isEmpty) { ^super.newCopyArgs(key) };

		^Pdef(key, Pcollect(
			{ |ev|
				SlcCF.resolve(ev);   // values of a Cantus Firmus, read as the event is played
				SlcMod.resolve(ev)
			},
			this.prManual(key, Pbind(\type, \slcNote, \slcKey, key, *args))
		));
	}

	*stop {
		// a cantus firmus keeps running, it is not one of the patterns
		Pdef.all.keysValuesDo { |k, v|
			if(k.asString.beginsWith("slcCF_").not) { v.stop };
		};
		pending.clear;
	}

	*next { |key, n = 1, values|
		^this.new(key).next(n, values)
	}

	// holds back events with \manual, true until a trigger arrives
	*prManual { |key, pattern|
		^Prout { |inval|
			var stream = pattern.asStream;
			var ev = stream.next(inval);
			var nxt;

			while { ev.notNil } {
				if(ev[\manual] == true) {
					var waiting = true, queue, age, first, group;

					while { waiting } {
						queue = pending[key];
						case
						{ queue.isNil or: { queue.isEmpty } } {
							inval = Event.silent(pollDur).yield;
						}
						{
							// values that came in together are collected for a short time
							age = SystemClock.seconds - queue[0][1];
							gather > 0 and: { queue[0][0].notNil } and: { age < gather }
						} {
							inval = Event.silent(
								(gather - age) * (thisThread.clock.tryPerform(\tempo) ? 1)
							).yield;
						}
						{ waiting = false };
					};

					first = queue.removeAt(0);
					group = [first[0]];
					if(gather > 0 and: { first[0].notNil }) {
						while {
							queue.notEmpty
							and: { queue[0][0].notNil }
							and: { (queue[0][1] - first[1]) <= gather }
						} {
							group = group.add(queue.removeAt(0)[0]);
						};
					};

					// values that were sent with the trigger replace those of the event
					first[0] !? { ev.putAll(this.prMerge(group)) };
				};

				// read mod values now, after any wait
				SlcMod.resolve(ev);

				// look one event ahead: a manual event followed by another
				// manual event only needs to wait for that one's trigger
				nxt = stream.next(inval);
				if(ev[\manual] == true and: { ev[\delta].isNil }) {
					if(nxt.notNil and: { nxt[\manual] == true }) {
						ev[\delta] = pollDur;
					};
				};

				inval = ev.yield;
				ev = nxt;
			};
		}
	}

	// the values of triggers that were sent together: a key that has the same value
	// in all of them keeps it, otherwise the values are collected in an array,
	// so that note: 60, note: 64 and note: 67 become the chord note: [60, 64, 67]
	*prMerge { |list|
		var keys = Set.new, result = ();

		if(list.size == 1) { ^list[0] };

		list.do { |v| v.keysDo { |k| keys.add(k) } };
		keys.do { |k|
			var vals = list.collect { |v| v[k] }.select { |x| x.notNil }.flat;
			result[k] = if(vals.every { |x| x == vals[0] }) { vals[0] } { vals };
		};
		^result
	}

	// ---------- events ----------

	/*
	Registers the \bendMidi event type and the parent event type \slcNote.
	The functions look up SLiCE.instance each time an event is played, so
	nothing here depends on the instance existing when this runs.
	SLiCE needs getters for: busyUntil, midiInstruments, synthGroup, masterBus,
	fxBus, reverbBus, tempoClock, waveshaperBuffers, buffers, cvInstruments,
	reservedSynthControls, server and fx.
	*/
	*installEvents {
		// a MIDI event type that can play microtonally using pitch bend
		Event.addEventType(\bendMidi, {
			var slc = SLiCE.instance;
			var freqs, amps, sustains, numVoices, channels, range, tail, noBend;
			var inst = slc.midiInstruments[~sound];
			var vst = inst !? { inst[\vstInstrument] }; // an SlcVSTInstrument, if it is one
			SlcMod.sync(currentEnvironment);

			if(currentEnvironment.isRest.not and: { vst.isNil or: { vst.ready } }) {
				freqs = ~detunedFreq.value.asArray; // includes scale, tuning, root etc.
				amps = ~amp.value.asArray;
				sustains = ~sustain.value.asArray;
				range = ~bendRange ? 1; // semitones; MUST match the synth. 0 turns pitch bend off
				noBend = range == 0;
				numVoices = ~numVoices ? 1; // the number of channels should correspond to the number of voices
				// without pitch bend there is no reason to spread the voices over channels
				channels = if(noBend) { [~chan ? 0] } { Array.series(numVoices) };
				tail = ~tail ? 0.5; // release time in seconds

				// plugin parameters in the event are set before the notes are played
				vst !? { vst.setFromEvent(currentEnvironment) };

				currentEnvironment[\channels] = channels;
				currentEnvironment[\bendRange] = range;

				freqs.do { |freq, i|
					var common;
					var exact = freq.cpsmidi;
					var note = exact.round.asInteger;
					var bend = if(noBend) { 8192 } { ((exact - note) / range * 8192 + 8192).round.asInteger.clip(0, 16383) };
					var sus = sustains.wrapAt(i);
					// pick the channel that has been free longest (or will be free first)
					var chan = channels.minItem { |c| slc.busyUntil[c] };

					common = (
						type: if(vst.notNil) { \vst_midi } { \midi },
						midiout: inst[\midiOut],
						vst: vst !? { vst.controller },
						chan: chan,
						lag: ~lag + (i * ~strum), timingOffset: ~timingOffset
					);

					slc.busyUntil[chan] = thisThread.seconds
					+ (sus / thisThread.clock.tempo) + tail;

					if(noBend.not) { common.copy.putAll((midicmd: \bend, val: bend)).play };

					common.copy.putAll((
						midicmd: \noteOn,
						// the small offset prevents e.g. 59.99999 truncating to 59
						freq: (note + 0.0001).midicps,
						amp: amps.wrapAt(i),
						sustain: sus
					)).play;
				};

				if(slc.midiInstruments[~sound][\controllers].isKindOf(Event)) {
					slc.midiInstruments[~sound][\controllers].keysValuesDo { |k, v|
						SlcMod.midiMod(currentEnvironment, k, v);
					};
				};
			};
		});

		Event.addParentType(\slcNote, (
			finish: {
				var slc = SLiCE.instance;
				SlcMod.sync(currentEnvironment);
				currentEnvironment[\prob] = ~prob ? 1.0;
				currentEnvironment[\group] = slc.synthGroup;
				currentEnvironment[\out] = slc.masterBus;
				// \fxOut is set for each pattern by SlcSends.route, further down
				currentEnvironment[\reverbOut] = slc.reverbBus;
				currentEnvironment[\beatDur] = { SLiCE.instance.tempoClock.beatDur };
				currentEnvironment[\eventDur] = ~dur ? 1.0;

				if(~shaperBufA.notNil) {
					currentEnvironment[\shaperBufA] = slc.waveshaperBuffers[~shaperBufA % slc.waveshaperBuffers.size];
				} {
					currentEnvironment[\shaperBufA] = slc.waveshaperBuffers[0];
				};
				if(~shaperBufB.notNil) {
					currentEnvironment[\shaperBufB] = slc.waveshaperBuffers[~shaperBufB % slc.waveshaperBuffers.size];
				} {
					currentEnvironment[\shaperBufB] = slc.waveshaperBuffers[1];
				};

				// check probability and select sounds if true, else \rest
				if([\note, \rest].wchoose(
					[currentEnvironment[\prob], 1 - currentEnvironment[\prob]]) == \note
				) {
					var snd;
					snd = slc.buffers[~sound] ? SynthDescLib.global[~sound] ? slc.midiInstruments[~sound] ?? {
						if(slc.cvInstruments[~sound].notNil) { slc.cvInstruments[~sound][\cvSynth] }
					};

					switch(snd.class,
						Buffer, {
							var usedSynthControls;

							// set the \buf key
							currentEnvironment[\buf] = slc.buffers[~sound].bufnum;

							// check numChannels and select \instrument
							case { slc.buffers[~sound].numChannels == 1 } {
								currentEnvironment[\instrument] = \samplePlayerMono
							};
							case { slc.buffers[~sound].numChannels == 2 } {
								currentEnvironment[\instrument] = \samplePlayerStereo
							};

							// pipe modulators into all relevant parameters
							usedSynthControls = SynthDescLib.global[currentEnvironment[\instrument]].controlDict;
							usedSynthControls.keysValuesDo { |k, v|
								if(slc.reservedSynthControls.includes(k).not) {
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
							usedSynthControls.keysValuesDo { |k, v|
								if(slc.reservedSynthControls.includes(k).not) {
									currentEnvironment[k] = SlcMod.synthMod(currentEnvironment, k, v.defaultValue);
								}
							};
						},

						Event, {
							currentEnvironment[\type] = \bendMidi;

							// pipe modulators into all relevant parameters for the already running input synth
							slc.server.bind { slc.midiInstruments[~sound][\hwInputSynth].set(
								\beatDur, currentEnvironment[\beatDur],
								\eventDur, currentEnvironment[\eventDur],
								\pan, SlcMod.synthMod(currentEnvironment, \pan, 0),
								\lpf, SlcMod.synthMod(currentEnvironment, \lpf, 16000),
								\lpr, SlcMod.synthMod(currentEnvironment, \lpr, 0.1),
								\hpf, SlcMod.synthMod(currentEnvironment, \hpf, 20),
								\hpr, SlcMod.synthMod(currentEnvironment, \hpr, 0.1),
								\saturation, SlcMod.synthMod(currentEnvironment, \saturation, 1.0),
								\amp, SlcMod.synthMod(currentEnvironment, \hwAmp, 1.0),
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
							currentEnvironment[\cvsynth] = slc.cvInstruments[~sound][\cvSynth];

							// pipe modulators into all relevant parameters
							usedSynthControls = SynthDescLib.global[currentEnvironment[\cvsynth].defName].controlDict;
							usedSynthControls.keysValuesDo { |k, v|
								if(slc.reservedSynthControls.includes(k).not) {
									currentEnvironment[k] = SlcMod.synthMod(currentEnvironment, k, v.defaultValue);
								}
							};

							// pipe modulators into all relevant parameters for the already running input synth
							slc.server.bind { slc.cvInstruments[~sound][\hwInputSynth].set(
								\beatDur, currentEnvironment[\beatDur],
								\eventDur, currentEnvironment[\eventDur],
								\pan, SlcMod.synthMod(currentEnvironment, \pan, 0),
								\lpf, SlcMod.synthMod(currentEnvironment, \lpf, 16000),
								\lpr, SlcMod.synthMod(currentEnvironment, \lpr, 0.1),
								\hpf, SlcMod.synthMod(currentEnvironment, \hpf, 20),
								\hpr, SlcMod.synthMod(currentEnvironment, \hpr, 0.1),
								\saturation, SlcMod.synthMod(currentEnvironment, \saturation, 1.0),
								\amp, if(~amp.isKindOf(Function)) { 1.0 } { SlcMod.synthMod(currentEnvironment, \amp, 1.0) },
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

					// set \fxOut and the send levels. Hardware instruments are routed by name.
					if(~type != \rest) {
						SlcSends.route(currentEnvironment, if([\bendMidi, \cv].includes(~type)) { ~sound });
					};

					// check for matching fx parameters and set them
					slc.fx.keysValuesDo { |k, synth|
						var def = SynthDescLib.global[synth.defName], usedFxControls;
						if(def.notNil) {
							usedFxControls = def.controlDict;
							usedFxControls.keysValuesDo { |par, val|
								if(slc.reservedSynthControls.includes(par).not) {
									currentEnvironment[par] = SlcMod.synthMod(
										currentEnvironment,
										par,
										val.defaultValue
									);
									slc.server.bind { synth.set(par, currentEnvironment[par]) };
								};
							};
						};
					};

					// parameters of VST effects (keys like \roomMix, see SlcVSTFx)
					if(~type != \rest) { SlcVSTFx.setFromEvent(currentEnvironment) };

					if(~type == \midi or: { ~type == \bendMidi }) {
						~amp = (~amp.value * (~midiAmpScale ? 2.0)).clip(0, 1);
					};
					// sub-divides the duration of the event according to the \div key
					// can also apply an envelope to the divisions
					Slc.subDivide(currentEnvironment); // doesn't work on MIDI instruments!
				} { currentEnvironment[\type] = \rest };
			}
		));
	}

	// Sub-divides an event into \div equal parts, optionally shaping the
	// amplitude of the parts with an envelope (\divEnv, \divCurve).
	// Called from the parent event, so it plays the extra parts itself.
	*subDivide { |envir|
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
				amp = envir.use { ~amp.value };
				level = { |i| amp * env.at(i / (div - 1) * env.duration) };
				envir[\amp] = level.(0);
			};

			(div - 1).do { |i|
				var ev = proto.copy;
				if(env.notNil) { ev[\amp] = level.(i + 1) };
				clock.sched(step * (i + 1), { ev.play; nil });
			};
		};
	}

	// ---------- handle ----------

	// allow n more manual events to play, up to maxPending in total.
	// An Event of values can be given, which replaces the keys of the event that
	// the trigger lets through: Slc(\a).next((note: 60, amp: 0.5)).
	// If more triggers are waiting than maxPending allows, the oldest are dropped.
	next { |n = 1, values|
		var queue;

		if(n.isKindOf(Event)) {
			values = n;
			n = 1;
		};

		queue = pending[key];
		if(queue.isNil) {
			queue = List.new;
			pending[key] = queue;
		};

		n.do { queue.add([values, SystemClock.seconds]) };
		while { queue.size > maxPending } { queue.removeAt(0) };
	}

	isPlaying {
		^(Pdef.all[key] !? { |p| p.isPlaying }) ? false
	}

	// discard triggers that have not been used yet
	clear {
		pending.removeAt(key);
	}

	pdef { ^Pdef(key) }

	// VST instruments are told to send their preset and parameters again, so
	// that starting a pattern restores its sound after manual changes in the editor
	play { |...args|
		SLiCE.instance !? { |slc|
			slc.midiInstruments.do { |inst| inst[\vstInstrument] !? { |v| v.resync } };
			SlcVSTFx.resyncAll;
		};
		^this.pdef.play(*args)
	}

	stop {
		this.clear;
		^this.pdef.stop
	}
}