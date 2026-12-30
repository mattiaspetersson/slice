/*
An external (hardware) effect for SLiCE. The signal of the effect bus is sent
to outputs of the audio interface, and what comes back on inputs of the
interface is played into the master, like the output of any other effect.

  l.addFx(\m7, SlcExternalFx(outputs: [2, 3], inputs: [2, 3]));
  SlcExternalFx.at(\m7).measure;   // measures the round trip latency

  Slc(\p, \sound, \saw, \degree, Pseq([0, 2, 4], inf), \m7, 0.4).play;

Channel numbers start at 0, like the buses of SuperCollider, so 2 and 3 are
the physical channels 3 and 4. If you prefer to count from 1, add base: 1.
One or two channels can be used for outputs and for inputs. Two channels
are stereo, one channel is mono (the stereo signal is summed for the send, and
the return is played on both sides). The server must have been booted with at
least as many output and input channels as are used.

The send level of a pattern works as for other effects, see SlcSends.

Latency:
The effect returns its signal later than the dry sounds, by the delay of the
audio interface and the effect itself. When latency is the measured round trip
in seconds (see measure), and compensate is true, the dry sound is delayed by
the same time, so that the dry and the effect line up. This delays everything
that does not come from an external effect, including the other effects, by
the longest latency of all compensated effects, and the effects with a shorter
latency are delayed to line up as well. Without compensation nothing is
delayed, which is fine for effects where timing is not critical, such as
reverbs.
*/

SlcExternalFx {
	classvar instances;     // effect name -> SlcExternalFx
	classvar <dryDelay;     // the synth that delays the dry signal, if an effect needs it
	classvar dryGroup;      // the effects group that synth was made for
	classvar <maxDelay = 0.5;

	var <outputs, <inputs, <latency, <compensate, <gain;
	var <sendSynth, <returnSynth;
	var fxName, host;

	*initClass {
		instances = IdentityDictionary.new;
	}

	*new { |outputs, inputs, latency = 0, compensate = false, gain = 1, base = 0|
		var outs = (outputs ? [0, 1]).asArray - base;
		var ins = (inputs ? [0, 1]).asArray - base;

		if(outs.size < 1 or: { outs.size > 2 } or: { ins.size < 1 } or: { ins.size > 2 }) {
			Error("SlcExternalFx: use one or two channels for outputs and for inputs.").throw;
		};

		^super.newCopyArgs(outs, ins, latency, compensate, gain)
	}

	*at { |name| ^instances[name] }

	*buildSynthDefs {
		// delays the dry signal, in place
		SynthDef(\slcDryDelay, { |bus, delay = 0|
			ReplaceOut.ar(bus, DelayN.ar(In.ar(bus, 2), maxDelay, Lag.kr(delay, 0.1)))
		}).add;
	}

	// Called by SLiCE when the effect is added, and again after Cmd-.
	start { |name, slc|
		var server = slc.server;

		fxName = name;
		host = slc;
		instances[name] = this;

		// after Cmd-. the old synths are gone, so they must not be touched
		// while the other effects are being restarted
		sendSynth = nil;
		returnSynth = nil;

		fork {
			var sendDef = ("slcExtSend_" ++ name).asSymbol;
			var returnDef = ("slcExtReturn_" ++ name).asSymbol;

			SlcExternalFx.buildSynthDefs;

			// the send synth only has the control in, so that no event key reaches it
			SynthDef(sendDef, { |in|
				var input = LeakDC.ar(In.ar(in, 2));
				var sig = if(outputs.size == 1) { Mix(input) * 0.5 } { input };
				sig = sig.asArray;
				outputs.do { |ch, i| Out.ar(ch, sig[i]) };
			}).add;

			SynthDef(returnDef, { |out, gain = 1, delay = 0|
				var ret = inputs.collect { |ch| SoundIn.ar(ch) };
				var sig = if(ret.size == 1) { ret[0].dup } { ret };
				sig = LeakDC.ar(sig) * Lag.kr(gain, 0.05);
				sig = DelayN.ar(sig, maxDelay, Lag.kr(delay, 0.1));
				Out.ar(out, Sanitize.ar(sig));
			}).add;

			server.sync;

			sendSynth = Synth(sendDef, [\in, SlcSends.effectBus(name).index], slc.fxGroup);
			slc.fx[name] = sendSynth;
			returnSynth = Synth(returnDef,
				[\out, slc.masterBus.index, \gain, gain], slc.fxGroup, \addToTail
			);

			SlcExternalFx.prUpdate(slc);
			"SlcExternalFx: '%' is running (latency % ms, %).".format(
				name, (latency * 1000).round(0.1),
				if(compensate) { "compensated" } { "not compensated" }
			).postln;
		};
	}

	// Closes the effect and removes it from SLiCE
	free {
		var s = sendSynth;
		sendSynth !? { |x| x.free };
		returnSynth !? { |x| x.free };
		sendSynth = nil;
		returnSynth = nil;
		host !? { |h|
			if(h.fx[fxName] === s) { h.fx.removeAt(fxName) };
		};
		if(instances[fxName] === this) { instances.removeAt(fxName) };
		SlcExternalFx.prUpdate(host);
	}

	// the round trip latency in seconds
	latency_ { |seconds|
		latency = seconds;
		SlcExternalFx.prUpdate(host);
	}

	// whether the dry signal is delayed to line up with the effect
	compensate_ { |flag|
		compensate = flag;
		SlcExternalFx.prUpdate(host);
	}

	// changes the latency by a number of milliseconds, to fine tune by ear.
	// A positive value delays the dry signal more.
	nudge { |ms|
		this.latency = latency + (ms / 1000);
		"SlcExternalFx: '%' latency is now % ms.".format(fxName, (latency * 1000).round(0.01)).postln;
	}

	// the level of the return
	gain_ { |g|
		gain = g;
		returnSynth !? { |s| s.set(\gain, g) };
	}

	/*
	Measures the round trip latency: a click is sent to the outputs, and the
	time until it comes back on the first input is measured. The result is
	used as latency and posted, so it can be put in the call that adds the effect.

	Stop the patterns first, and turn down what is connected to the effect: a
	short click is sent out. The effect should pass the signal, so set it to
	bypass or let some dry signal through, and choose a setting without a long
	pre-delay. The click is quiet (amp) and is repeated a few times, the median
	is used. Takes a few seconds.
	*/
	measure { |repeats = 3, amp = 0.3, threshold = 0.3, action|
		var slc = host;
		var server;

		if(slc.isNil) {
			"SlcExternalFx: add the effect to SLiCE before measuring.".warn;
			^this
		};
		server = slc.server;

		fork {
			var results = List.new, peaks = List.new;
			var def = ("slcExtMeasure_" ++ fxName).asSymbol;
			var frames = (server.sampleRate * 0.5).asInteger;

			SynthDef(def, { |bufnum|
				var click = Impulse.ar(0) * amp;
				outputs.do { |ch| Out.ar(ch, click) };
				RecordBuf.ar(SoundIn.ar(inputs[0]), bufnum, loop: 0, doneAction: 2);
			}).add;
			server.sync;

			repeats.do {
				var buf = Buffer.alloc(server, frames, 1);
				var cond = Condition(false);
				var data, peak, index;

				server.sync;
				Synth(def, [\bufnum, buf]);
				0.7.wait;

				buf.loadToFloatArray(action: { |a|
					data = a;
					cond.test = true;
					cond.signal;
				});
				cond.wait;
				buf.free;

				peak = data.abs.maxItem;
				if(peak < 0.003) {
					"SlcExternalFx: no signal came back on input %. Check the connections and the effect.".format(
						inputs[0] + 1
					).warn;
				} {
					index = data.detectIndex { |v| v.abs > (peak * threshold) };
					results.add(index);
					peaks.add(data.abs.maxIndex);
				};
			};

			if(results.notEmpty) {
				var sorted = results.asArray.sort;
				var samples = sorted[sorted.size div: 2];
				var seconds = samples / server.sampleRate;

				this.latency = seconds;
				"SlcExternalFx: '%' round trip latency: % ms (% samples, measurements: %).".format(
					fxName, (seconds * 1000).round(0.01), samples, sorted
				).postln;
				"The click reached its peak % ms later than it was first seen. If the effect smears sound that much, the compensation may need to be adjusted by ear, see nudge.".format(
					((peaks.asArray.sort[peaks.size div: 2] - samples) / server.sampleRate * 1000).round(0.1)
				).postln;
				"Use latency: % when adding the effect, and compensate: true to line up the dry signal.".format(
					seconds.round(0.0001)
				).postln;
				action.value(seconds);
			};
		};
	}

	// ---------- private ----------

	// the dry signal is delayed by the longest latency of the compensated effects
	*prUpdate { |slc|
		var active, longest;

		if(slc.isNil) { ^this };

		// after Cmd-. the groups, and the synth in them, are new
		if(dryGroup !== slc.fxGroup) {
			dryDelay = nil;
			dryGroup = slc.fxGroup;
		};

		active = instances.select { |f| f.compensate and: { f.latency > 0 } }.values;
		longest = if(active.isEmpty) { 0 } {
			active.collect { |f| f.latency }.maxItem.min(maxDelay)
		};

		if(longest > 0) {
			if(dryDelay.isNil) {
				dryDelay = Synth.after(slc.fxGroup, \slcDryDelay,
					[\bus, slc.masterBus.index, \delay, longest]
				);
			} {
				dryDelay.set(\delay, longest);
			};
		} {
			dryDelay !? { |s| s.free };
			dryDelay = nil;
		};

		instances.do { |f| f.prPlace(longest) };
	}

	// the return is played after the dry delay, with the delay that lines it up
	prPlace { |longest|
		var comp = compensate and: { latency > 0 };

		if(returnSynth.isNil) { ^this };

		returnSynth.set(\delay, if(comp) { (longest - latency).max(0) } { 0 });

		if(SlcExternalFx.dryDelay.notNil) {
			returnSynth.moveAfter(SlcExternalFx.dryDelay);
		} {
			host !? { |h| returnSynth.moveToTail(h.fxGroup) };
		};
	}
}