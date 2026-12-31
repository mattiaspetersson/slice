/*
Adapter class for SLiCE, for plugging in Ndef's into non-control inputs of patterns.
I.e., for use with MIDI instruments and lang-side lfo:s.

If the key (or the optional ctrl: argument) matches an entry in
SLiCE.instance.externalControllers, the function receives that controller's
value as a bipolar (-1..1) signal, like an LFO. With no function, the raw
0..1 value is output.

  SLiCE.instance.addCtrl(\knob3, \midi, [21, 0]);
  \cutoff, SlcMod(\knob3, { |val| val.range(400, 1200) })
  \amp,    SlcMod(\knob3amp, { |val| val.unipolar * 0.3 }, ctrl: \knob3)

Language-side parameters (dur, degree, octave, ... see langParams) can also
take an SlcMod directly. sync replaces it with the mod's current value, read
once per event. Until the mod is running, the default from langParams is used.

  \dur, SlcMod(\knob1, { |val| val.range(0.25, 1.5) })
*/

SlcMod {
	var <key, func, rate, ctrl;
	var server, <ndef, <ndefBus, reader, <replyID, <oscKey;
	var <consumers;    // slot -> param name
	var midiTargets;   // slot -> (ccNum -> [midiOut, channels])
	var <running, generation, stopToken, ready;

	classvar <all;
	classvar bindings; // event routine -> (param -> SlcMod)
	classvar leases;   // event routine -> id of its latest expiry check
	classvar <>releaseTime; // seconds to wait before stopping an unused mod
	classvar <>leaseMargin; // extra seconds to wait for a pattern's next event
	classvar <>langParams;  // lang-side params that need numbers -> default value

	*initClass {
		all = IdentityDictionary.new;
		bindings = IdentityDictionary.new;
		leases = IdentityDictionary.new;
		releaseTime = 1;
		leaseMargin = 0.5;
		langParams = IdentityDictionary[
			\dur -> 0.5,
			\delta -> 0.5,
			\stretch -> 1,
			\legato -> 0.8,
			\degree -> 0,
			\note -> 0,
			\octave -> 4,
			\ctranspose -> 0,
			\mtranspose -> 0
		];
		CmdPeriod.add(this);
	}

	*new { |key, func, rate = 30, ctrl|
		var existing;
		key = key.asSymbol;
		existing = all[key];
		if(existing.isNil) {
			^super.newCopyArgs(key, func, rate, ctrl !? { ctrl.asSymbol }).init;
		} {
			^existing.setFunc(func, ctrl);
		};
	}

	init {
		all[key] = this;
		consumers = IdentityDictionary.new;
		midiTargets = IdentityDictionary.new;
		server = SLiCE.instance.server ? Server.default;
		replyID = UniqueID.next;
		oscKey = ("SlcMod_" ++ replyID).asSymbol;
		running = false;
		ready = false;
		generation = 0;
		stopToken = 0;
		this.start;
	}

	// ---------- resources ----------

	start {
		var thisGeneration;

		if(running) { ^this };
		running = true;
		generation = generation + 1;
		thisGeneration = generation;
		all[key] = this;

		ndef = Ndef(key, this.prSource);
		ndefBus = ndef.bus;

		// one responder per SlcMod, serving all of its MIDI targets
		OSCdef(oscKey, { |msg|
			if(msg[2] == replyID) {
				midiTargets.do { |ccs|
					ccs.keysValuesDo { |ccNum, target|
						var midiOut = target[0], channels = target[1];
						channels.do { |chan|
							midiOut.control(chan, ccNum, msg[3]);
						};
					};
				};
			};
		}, '/slcMod');

		fork {
			var defName;
			server.sync;
			// the mod may have been stopped or restarted while we waited
			if(running and: { generation == thisGeneration }) {
				defName = if(ndef.rate == \audio) {
					\slcModReader_ar
				} {
					\slcModReader_kr
				};
				reader = Synth.after(ndef.group, defName, [
					\bus, ndefBus.index,
					\replyID, replyID,
					\rate, rate
				]);
				// give the Ndef a moment to write real values to its bus
				0.1.wait;
				if(running and: { generation == thisGeneration }) {
					ready = true;
				};
			};
		};
	}

	stop {
		if(running.not) { ^this };
		running = false;
		ready = false;
		// lets dependants, such as VST instruments, let go of the bus
		this.changed(\stop);
		OSCdef(oscKey).free;
		reader !? { reader.free };
		reader = nil;
		ndef.clear; // frees the synths, group and bus
		// clear leaves the empty proxy registered, so remove that too
		Ndef.all[ndef.server.name] !? { |space| space.envir.removeAt(key) };
		ndef = nil;
		ndefBus = nil;
	}

	// permanently remove; don't call while a pattern still uses this object
	free {
		stopToken = stopToken + 1;
		this.stop;
		consumers.clear;
		midiTargets.clear;
		if(all[key] === this) { all.removeAt(key) };
	}

	setFunc { |newFunc, newCtrl|
		stopToken = stopToken + 1; // cancel any pending stop
		newFunc !? { func = newFunc };
		newCtrl !? { ctrl = newCtrl.asSymbol };
		if(running) {
			if(newFunc.notNil or: { newCtrl.notNil }) {
				ndef.source = this.prSource;
			};
		} {
			this.start;
		};
	}

	// the source the Ndef actually runs
	prSource {
		var c = SLiCE.instance.externalControllers[ctrl ? key];
		var f = func;
		var index;

		// not a controller: behaves exactly as a plain SlcMod
		// (a controller without a bus, such as a cantus firmus, is not a signal)
		if(c.isNil or: { c[\ctrlBus].isNil }) { ^f };

		// controller bus holds 0..1; hand the function a bipolar signal
		index = c[\ctrlBus].index;
		f = f ? { |val| val.unipolar };
		^{ f.value(In.kr(index).linlin(0, 1, -1, 1)) };
	}

	// ---------- language-side values ----------

	// current value as a number, for parameters that must be numbers.
	// Returns default until the mod is running (and for non-local servers).
	value { |default = 0|
		^if(ready and: { ndefBus.notNil }) {
			ndefBus.getSynchronous
		} {
			default
		};
	}

	// optional explicit form: a pattern that reads the value each event
	//   \dur, SlcMod(\knob1, { |val| val.range(0.25, 1.5) }).lang(0.5)
	// hold = seconds the mod stays alive after the last event
	lang { |default = 0, hold = 4|
		^Pfunc { this.prLang(default, hold) }
	}

	// value for one event; keeps the mod alive for hold seconds
	prLang { |default = 0, hold = 4|
		stopToken = stopToken + 1;
		if(running.not) { this.start };
		this.prScheduleStop(hold);
		^this.value(default)
	}

	// Replace SlcMods in lang-side params (see langParams) with numbers.
	// Use on events as they leave a pattern, before anything computes with
	// dur, e.g. before a Psync:
	//   Pcollect({ |ev| SlcMod.resolve(ev) }, pattern)
	//   pattern.collect { |ev| SlcMod.resolve(ev) }
	// hold = seconds a mod stays alive after the last event that used it
	*resolve { |event, hold = 4|
		langParams.keysValuesDo { |param, default|
			var v = event[param];
			if(v.isKindOf(SlcMod)) {
				event[param] = v.prLang(default, hold);
			};
		};
		^event
	}

	// ---------- bindings ----------

	bind { |slot, param|
		stopToken = stopToken + 1;
		consumers[slot] = param;
		this.start; // revives a stopped mod
	}

	unbind { |slot|
		consumers.removeAt(slot);
		midiTargets.removeAt(slot);
		if(consumers.isEmpty) { this.prScheduleStop };
	}

	prScheduleStop { |wait|
		var token;
		stopToken = stopToken + 1;
		token = stopToken;
		SystemClock.sched(wait ? releaseTime, {
			if((token == stopToken) and: { consumers.isEmpty }) {
				this.stop;
			};
			nil
		});
	}

	// call once at the top of each event type, before any adapters
	*sync { |envir|
		var owner = thisThread.threadPlayer;
		var old, current, isRest;

		// ignore events played outside a routine
		if(owner.isKindOf(Routine).not) { ^this };

		old = bindings[owner] ?? { IdentityDictionary.new };
		current = IdentityDictionary.new;
		isRest = envir.isRest;

		envir.keysValuesDo { |param, value|
			if(value.isKindOf(SlcMod)) {
				var slot = this.prSlot(owner, param);
				current[param] = value;
				value.bind(slot, param);
				// midiMod re-adds its targets below. This drops stale ones,
				// e.g. after switching from a MIDI instrument to a sample.
				// Rests leave them alone, so CCs continue through rests.
				if(isRest.not) { value.prClearTargets(slot) };
			};
		};

		// Parameters the language computes with (dur etc.) can't hold an
		// SlcMod, so swap in its current value. Done in a separate pass,
		// since the event can't be modified while it is being iterated.
		current.keysValuesDo { |param, mod|
			langParams[param] !? { |default|
				envir[param] = mod.value(default);
			};
		};

		old.keysValuesDo { |param, mod|
			if(current[param] !== mod) {
				mod.unbind(this.prSlot(owner, param));
			};
		};

		if(current.notEmpty) {
			bindings[owner] = current;
			this.prRenew(owner, envir);
		} {
			bindings.removeAt(owner);
			leases.removeAt(owner);
		};
	}

	*releaseOwner { |owner|
		var old = bindings.removeAt(owner);

		leases.removeAt(owner);
		old !? {
			old.keysValuesDo { |param, mod|
				mod.unbind(this.prSlot(owner, param));
			};
		};
	}

	// release the owner's bindings if its next event doesn't arrive in time
	*prRenew { |owner, envir|
		var id = UniqueID.next;
		var tempo = thisThread.clock.tryPerform(\tempo) ? 1;
		var wait = (envir.delta.value / tempo) + leaseMargin;

		leases[owner] = id;
		SystemClock.sched(wait, {
			if(leases[owner] == id) { this.releaseOwner(owner) };
			nil
		});
	}

	*prSlot { |owner, param|
		^(owner.identityHash.asString ++ "/" ++ param).asSymbol
	}

	prClearTargets { |slot|
		midiTargets.removeAt(slot);
	}

	prAddTarget { |slot, ccNum, midiOut, channels|
		if(midiTargets[slot].isNil) {
			midiTargets[slot] = IdentityDictionary.new;
		};
		midiTargets[slot][ccNum] = [midiOut, channels];
	}

	*cmdPeriod {
		leases.clear;
		bindings.clear;
		all.do { |mod|
			mod.consumers.clear;
			mod.prClearAllTargets;
			mod.stop;
		};
		// objects stay in 'all', so patterns holding them can revive them
	}

	prClearAllTargets {
		midiTargets.clear;
	}

	// ---------- adapters ----------

	*synthMod { |envir, key, defaultValue = 0|
		var value = envir[key];

		if(value.isNil) { ^defaultValue };
		if(value.isKindOf(SlcMod)) { ^value.start.ndef.asMap };
		^value
	}

	*midiMod { |envir, key, ccNum, defaultValue = 0|
		var value = envir[key];
		var midiOut = SLiCE.instance.midiInstruments[envir[\sound]][\midiOut];
		var channels = envir[\channels].asArray;
		var owner, slot;

		if(value.isKindOf(SlcMod)) {
			owner = thisThread.threadPlayer;
			if(owner.isKindOf(Routine)) {
				slot = this.prSlot(owner, key);
				// only if sync has registered this binding
				if(value.consumers[slot].notNil) {
					value.prAddTarget(slot, ccNum, midiOut, channels);
				};
			};
		} {
			channels.do { |chan|
				midiOut.control(chan, ccNum, value ? defaultValue);
			};
		};
	}

	*buildSynthDefs {
		// OSC SlcMod Reader SynthDefs, for audio and control rate Ndefs.
		SynthDef(\slcModReader_ar, { |bus = 0, replyID = 0, rate = 30|
			var sig = In.ar(bus, 1);
			SendReply.ar(Impulse.ar(rate), '/slcMod', sig, replyID);
		}).add;

		SynthDef(\slcModReader_kr, { |bus = 0, replyID = 0, rate = 30|
			var sig = In.kr(bus, 1);
			SendReply.kr(Impulse.kr(rate), '/slcMod', sig, replyID);
		}).add;
	}
}