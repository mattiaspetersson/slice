/*
Independent effect send levels for each pattern, and for each hardware
instrument.

Every pattern (identified by the \slcKey of its events) gets its own stereo
bus, which its note synths write to through \fxOut. For each effect that the
pattern sends to, a small send synth reads that bus, applies the level and
writes to the effect's own input bus:

  note synths -> pattern bus -> send synth (level) -> effect bus -> effect

The send synths live in a group between the note synths and the effects.
They are created when an event first has a level above zero for an effect,
and freed together with the pattern's bus once the pattern hasn't played
for idleTime seconds.

A hardware (MIDI or CV) instrument has one input synth, so its sends are
per instrument, not per pattern. The input synth must write its signal to
SlcSends.instrumentBus(name). These sends are never freed on idle, since the
instrument keeps sounding after the last event.

The level of an effect is set with an event key named like the effect:
  Slc(\a, \sound, \x, \vrb, 0.3, ...)
It can also be an SlcMod.
*/

SlcSends {
	classvar <>idleTime = 4;   // seconds without events before a pattern's sends are freed
	classvar records;          // key -> (bus, permanent, sends, levels, freeAt)
	classvar effectBuses;      // effect name -> input Bus of the effect
	classvar instrumentBuses;  // hardware instrument name -> Bus its input synth writes to
	classvar group;            // group for the send synths
	classvar sweeping;

	*initClass {
		records = IdentityDictionary.new;
		effectBuses = IdentityDictionary.new;
		instrumentBuses = IdentityDictionary.new;
		sweeping = false;
		// reset is called by SLiCE when it rebuilds itself after Cmd-.
	}

	*buildSynthDefs {
		SynthDef(\slcSend, { |in, out, level = 0|
			Out.ar(out, In.ar(in, 2) * Lag.kr(level, 0.01));
		}).add;
	}

	// the input bus of an effect, allocated the first time it is asked for
	*effectBus { |name|
		if(effectBuses[name].isNil) {
			effectBuses[name] = Bus.audio(SLiCE.instance.server, 2);
		};
		^effectBuses[name]
	}

	// the bus that the input synth of a hardware instrument writes to
	*instrumentBus { |name|
		if(instrumentBuses[name].isNil) {
			instrumentBuses[name] = Bus.audio(SLiCE.instance.server, 2);
		};
		^instrumentBuses[name]
	}

	// call from the parent event, for every event that uses the effects.
	// instrument is the name of a hardware instrument, or nil for a pattern
	// that plays synths or samples. Updates the send levels, and for
	// patterns sets \fxOut.
	*route { |envir, instrument|
		var slc = SLiCE.instance;
		var key, rec, dur, inst;
		var changes = List.new;

		if(instrument.notNil) {
			// hardware that isn't routed through SLiCE has no signal to send
			inst = slc.midiInstruments[instrument] ?? { slc.cvInstruments[instrument] };
			if(inst.isNil or: { inst[\hwInputSynth].isNil }) { ^this };
			key = ("hw_" ++ instrument).asSymbol;
			rec = records[key] ?? {
				this.prNewRecord(key, this.instrumentBus(instrument), true)
			};
		} {
			key = envir[\slcKey] ? \default;
			rec = records[key] ?? { this.prNewRecord(key, nil, false) };

			dur = envir[\dur].value;
			if(dur.isNumber.not) { dur = 1 };
			rec[\freeAt] = SystemClock.seconds + idleTime + dur;
			envir[\fxOut] = rec[\bus];
		};

		slc.fx.keysDo { |name|
			var level = SlcMod.synthMod(envir, name, 0);
			if(rec[\sends][name].isNil) {
				if(level != 0) { changes.add([name, level, true]) };
			} {
				if(level != rec[\levels][name]) { changes.add([name, level, false]) };
			};
		};

		if(changes.notEmpty) {
			// one bundle, sent with the server latency like the notes themselves
			slc.server.bind {
				changes.do { |c|
					var name = c[0], level = c[1];
					if(c[2]) {
						rec[\sends][name] = Synth(\slcSend, [
							\in, rec[\bus].index,
							\out, this.effectBus(name).index,
							\level, level
						], this.prGroup);
						// make sure the effect reads from the bus this send writes to
						slc.fx[name] !? { |fxSynth| fxSynth.set(\in, this.effectBus(name).index) };
					} {
						rec[\sends][name].set(\level, level);
					};
					rec[\levels][name] = level;
				};
			};
		};
	}

	// free everything that feeds an effect. Call when the effect is removed.
	*removeEffect { |name|
		records.do { |rec|
			rec[\sends][name] !? { |synth|
				synth.free;
				rec[\sends].removeAt(name);
				rec[\levels].removeAt(name);
			};
		};
		effectBuses.removeAt(name) !? { |bus|
			SystemClock.sched(1, { bus.free; nil });
		};
	}

	*prGroup {
		group ?? { group = Group.before(SLiCE.instance.fxGroup) };
		^group
	}

	*prNewRecord { |key, bus, permanent|
		var rec = (
			bus: bus ?? { Bus.audio(SLiCE.instance.server, 2) },
			permanent: permanent,
			sends: IdentityDictionary.new,
			levels: IdentityDictionary.new,
			freeAt: 0
		);
		records[key] = rec;
		if(permanent.not) { this.prStartSweeper };
		^rec
	}

	// a single routine looks for patterns that have gone quiet
	*prStartSweeper {
		if(sweeping.not) {
			sweeping = true;
			SystemClock.sched(2, {
				this.prSweep;
				// keep going as long as there are patterns that can expire
				if(records.any { |rec| rec[\permanent].not }) { 2 } { sweeping = false; nil }
			});
		};
	}

	*prSweep {
		var now = SystemClock.seconds;
		records.keys.do { |key|
			var rec = records[key];
			if(rec[\permanent].not and: { rec[\freeAt] < now }) {
				records.removeAt(key);
				rec[\sends].do { |synth| synth.free };
				// wait a little, in case a late note is still writing to the bus
				SystemClock.sched(1, { rec[\bus].free; nil });
			};
		};
	}

	*reset {
		// the server has freed all nodes. The buses of patterns are freed,
		// those of effects and hardware instruments stay allocated.
		records.do { |rec| if(rec[\permanent].not) { rec[\bus].free } };
		records.clear;
		group = nil;
	}
}