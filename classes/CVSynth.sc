// CVSynth.sc -- a pattern-playable CV/gate voice for DC-coupled audio interfaces
//
// Pitch is sent as 1 V/oct, optional gate, plus any number of auxiliary CVs
// (filter cutoff, resonance, VCA level ...). Plays from Pbind/Pdef via the
// custom event type \cv, so \degree, \scale (incl. tunings), \octave, \root,
// \ctranspose, \detune, \freq, \midinote, \dur, \legato ... all work.
//
// Optional calibration: measures the oscillator through an audio input and
// builds a volts -> frequency table that is inverted on every note, which
// compensates for scale errors, offsets and non-linear tracking.
// Frequency is measured by counting waveform cycles over the whole window
// (sample-accurate edge times), not with Pitch.kr.

CVSynth {
	var <>server, <pitchChan, <gateChan, <aux;
	var <>refFreq = 261.6256;   // frequency at 0 V (used until calibrated)
	var <>voltsPerUnit = 10;    // volts at digital 1.0 (ES-9: 10; measure yours!)
	var <>gateVolts = 5;        // gate high level
	var <>retrigger = true;     // drop the gate between overlapping notes
	var <>gateDelay = 0.003;    // pitch leads gate by this much; also min gate-low time on retrigger
	var <glide = 0;
	var <synth, <defName;
	var <calVolts, <calLog2;
	var noteCount = 0, gateOpen = false;

	*initClass {
		Class.initClassTree(Event);
		Event.addEventType(\cv, { |server|
			// SlcMod (if installed) has to see the event before anything reads its values.
			// Looked up by name so CVSynth also compiles without SlcMod.
			\SlcMod.asClass !? { |c| c.sync(currentEnvironment) };
			~cvsynth.playEvent(currentEnvironment);
		});
	}

	// pitchChan/gateChan: hardware output indices (0-based). gateChan may be nil.
	// aux: (key: (chan: 4, spec: ControlSpec(0, 1), volts: [0, 5]), ...)
	// Numeric event values are mapped through spec -> 0..1 -> the volts range.
	// An Ndef/Bus (or \c12 / \a12 map symbol) as the value maps that bus onto the
	// aux instead, in the same spec units (0..1 by default); so does an SlcMod.
	// A later numeric value unmaps it again.
	// Declare aux before start; call start again after changing voltsPerUnit.
	*new { |pitchChan = 0, gateChan, aux, server|
		^super.new.init(pitchChan, gateChan, aux, server)
	}

	init { |p, g, a, s|
		pitchChan = p;
		gateChan = g;
		aux = a ?? { () };
		server = s ?? { Server.default };
		defName = ("cvSynth" ++ UniqueID.next).asSymbol;
	}

	// ---- lifecycle -------------------------------------------------------

	start {
		var pc = pitchChan, gc = gateChan, auxDefs = aux, name = defName, vpu = voltsPerUnit;
		if(synth.notNil) { synth.free };
		SynthDef(name, {
			var pitch = NamedControl.kr(\pitch, 0);
			var lagT = NamedControl.kr(\glide, 0);
			Out.ar(pc, Lag.ar(K2A.ar(pitch), lagT));
			if(gc.notNil) {
				Out.ar(gc, K2A.ar(NamedControl.kr(\gate, 0)));
			};
			auxDefs.keysValuesDo { |key, def|
				// the control carries a value in spec units (set from the language, or
				// mapped to a bus); spec -> 0..1 -> volts happens here, so modulators
				// use the same units as numbers in a pattern
				var v = def.at(\volts) ? [0, 5];
				var spec = (def.at(\spec) ? \unipolar).asSpec;
				var norm = spec.unmap(NamedControl.ar(("aux_" ++ key).asSymbol, spec.minval));
				Out.ar(def.at(\chan), (norm * ((v[1] - v[0]) / vpu)) + (v[0] / vpu));
			};
		}).add;
		^fork {
			server.sync;
			synth = Synth.tail(server, name, [\glide, glide]);
			synth.register(true);
			gateOpen = false;
		}
	}

	free {
		if(synth.notNil) { synth.free; synth = nil };
		gateOpen = false;
	}

	glide_ { |t|
		glide = t;
		if(synth.notNil) { synth.set(\glide, t) };
	}

	// ---- pattern helper --------------------------------------------------

	// ~vco.pbind(\degree, Pseq(...), \dur, 0.25, \cutoff, Pwhite(0.2, 0.9))
	pbind { |... args|
		^Pbind(*([\type, \cv, \cvsynth, this] ++ args))
	}

	// ---- pitch <-> voltage -----------------------------------------------

	// volts needed so that the oscillator actually sounds at freq
	voltsForFreq { |freq|
		var lf = freq.max(1e-3).log2;
		var v = if(calVolts.isNil) { lf - refFreq.log2 } { this.prInvert(lf) };
		^v.clip(voltsPerUnit.neg, voltsPerUnit)
	}

	// piecewise-linear inverse of the measured log2(freq) -> volts table,
	// extrapolating with the end segments
	prInvert { |lf|
		var n = calLog2.size, i, dx;
		i = (calLog2.indexOfGreaterThan(lf) ? (n - 1)).clip(1, n - 1);
		dx = calLog2[i] - calLog2[i - 1];
		^calVolts[i - 1] + ((lf - calLog2[i - 1]) * (calVolts[i] - calVolts[i - 1]) / dx)
	}

	auxName { |key| ^("aux_" ++ key).asSymbol }

	// What to send to the aux control for an event/user value:
	//  - a number: sent as is, in spec units (the synth maps spec -> 0..1 -> volts)
	//  - an SlcMod: its Ndef is mapped (the \cv event type calls SlcMod.sync first)
	//  - an Ndef/NodeProxy, a Bus, or a map symbol (\c12, \a12): that bus is mapped
	//    to the control, so it should carry spec units (0..1 for the default spec)
	//  - anything else: nil (ignored)
	auxValue { |def, val|
		var slc = \SlcMod.asClass;
		if(val.isFunction) { val = val.value };
		case
		{ slc.notNil and: { val.isKindOf(slc) } } { ^val.start.ndef.asMap }
		{ val.isNumber } { ^val }
		{ val.isKindOf(Symbol) or: { val.isKindOf(String) } } { ^val.asSymbol }
		{ val.isKindOf(BusPlug) } { ^val.bus !? { |b| b.asMap } }
		{ val.isKindOf(Bus) } { ^val.asMap };
		^nil
	}

	// ---- playing ---------------------------------------------------------

	playEvent { |ev|
		var freq, sust, lat, args, doGate, doRetrig, myId, clock, gAmp;
		if(synth.isNil or: { synth.isPlaying.not }) {
			"CVSynth: not started".warn;
		} {
			clock = thisThread.clock;
			gAmp = gateVolts / voltsPerUnit;
			args = [];
			ev.use {
				freq = ~detunedFreq.value.asArray.first;
				sust = ~sustain.value.asArray.first;   // beats
				lat = ~latency ?? { server.latency };
				doGate = gateChan.notNil and: { ~sendGate != false };
				doRetrig = ~retrig ?? { retrigger };
				args = args ++ [\pitch, this.voltsForFreq(freq) / voltsPerUnit];
				if(~glide.notNil) { args = args ++ [\glide, ~glide.value] };
				aux.keysValuesDo { |key, def|
					var val = currentEnvironment[key], m;
					if(val.notNil) {
						m = this.auxValue(def, val);
						if(m.notNil) { args = args ++ [this.auxName(key), m] };
					};
				};
			};

			noteCount = noteCount + 1;
			myId = noteCount;
			server.sendBundle(lat, synth.setMsg(*args));

			if(doGate) {
				if(gateOpen and: { doRetrig }) {
					server.sendBundle(lat, synth.setMsg(\gate, 0));
					server.sendBundle(lat + gateDelay, synth.setMsg(\gate, gAmp));
				} {
					if(gateOpen.not) {
						server.sendBundle(lat + gateDelay, synth.setMsg(\gate, gAmp));
					};
				};
				gateOpen = true;
				if(sust.isNumber and: { sust < inf }) {
					clock.sched(sust, {
						// only the most recent note closes the gate (legato-safe)
						if(myId == noteCount) {
							server.sendBundle(lat, synth.setMsg(\gate, 0));
							gateOpen = false;
						};
						nil
					});
				};
			};
		};
	}

	// manual control, e.g. ~vco.setAux(\cutoff, 0.5)
	setAux { |key, val|
		var def = aux.at(key);
		if(def.notNil and: { synth.notNil }) {
			this.auxValue(def, val) !? { |m| synth.set(this.auxName(key), m) };
		};
	}

	// ---- calibration -----------------------------------------------------

	// Feed the oscillator's audio output into hardware input inChan.
	// Open any VCA/filter by hand (or via gate with holdGate) and keep the
	// level steady. Sweeps vLo..vHi in `step` volts and measures frequency.
	// For each point it posts frequency, signal level and cycle count; if
	// nothing is found it tells you whether there was no signal at all or a
	// signal without usable cycles.
	// window: measuring time per point (need >= ~4 cycles, so very low
	// frequencies want a longer window). minAmp: signals weaker than 3x this are
	// ignored. maxFreq: frequencies above this are not trusted (default 0.35 * sample rate).
	calibrate { |inChan = 0, vLo = -2, vHi = 5, step = 0.25, settle = 0.35,
		window = 0.5, holdGate = true, minAmp = 0.005, maxFreq, action|
		if(synth.isNil or: { synth.isPlaying.not }) {
			"CVSynth: start the synth first".warn;
			^nil
		};
		^fork {
			var volts = (vLo, vLo + step .. vHi);
			var rows = List.new, vals = List.new, clean = List.new;
			var replyID = 7731, resp, fails = 0, found = false;
			// edge counting gets unreliable near Nyquist, so don't trust frequencies above this
			var maxF = maxFreq ?? { server.sampleRate * 0.35 };
			SynthDef(\cvCalListen, { |in = 0, reply = 7731, minAmp = 0.005|
				var sig = LeakDC.ar(SoundIn.ar(in), 0.999);
				var amp = Amplitude.kr(sig, 0.02, 0.3);
				var th = (amp * 0.4).max(minAmp);   // absolute floor keeps noise from triggering
				var gate = Schmidt.ar(sig, th.neg, th);     // hysteresis comparator
				var edge = HPZ1.ar(gate) > 0;               // rising edges
				var cnt = PulseCount.ar(edge);              // cycles so far
				var t = Sweep.ar(0, 1);                     // seconds since start
				var tLast = Latch.ar(t, edge);              // time of the latest edge
				SendReply.kr(Impulse.kr(20), '/cvCalPitch',
					[A2K.kr(cnt), A2K.kr(tLast), amp], reply);
			}).add;
			server.sync;

			synth.set(\glide, 0);
			if(holdGate and: { gateChan.notNil }) {
				synth.set(\gate, gateVolts / voltsPerUnit);
			};
			resp = OSCFunc({ |msg|
				if(msg[2] == replyID) { vals.add([msg[3], msg[4], msg[5]]) };
			}, '/cvCalPitch', server.addr);

			"CVSynth: calibrating % points...".format(volts.size).postln;
			volts.do { |v|
				var node, f, cycles, amp, first, lastR;
				if(fails < 4) {
				synth.set(\pitch, v / voltsPerUnit);
				settle.wait;
				vals.clear;
				node = Synth(\cvCalListen, [\in, inChan, \reply, replyID, \minAmp, minAmp],
					server, \addToTail);
				0.25.wait;          // let the level follower settle
				vals.clear;
				window.wait;
				node.free;
				if(vals.size >= 2) {
					first = vals.first;
					lastR = vals.last;
					cycles = lastR[0] - first[0];
					amp = vals.collect { |r| r[2] }.maxItem;
					if((cycles >= 4) and: { amp >= (minAmp * 3) } and: { lastR[1] > first[1] }
						and: { (cycles / (lastR[1] - first[1])) <= maxF }) {
						f = cycles / (lastR[1] - first[1]);
						rows.add([v, f]);
						fails = 0;
						found = true;
						postf("  % V -> % Hz   (level %, % cycles)\n",
							v.round(0.001), f.round(0.01), amp.round(0.001), cycles.asInteger);
					} {
						postf("  % V -> %  (level %, % cycles) skipped\n", v.round(0.001),
							if(amp < (minAmp * 3)) { "signal too weak" } {
								if(cycles >= 4) { "above measurable range" } { "no usable cycles" }
							},
							amp.round(0.0001), cycles.asInteger);
						if(found) { fails = fails + 1 };
						if(fails >= 4) { "  (signal lost, ending sweep)".postln };
					};
				} {
					postf("  % V -> no data received from the listener\n", v.round(0.001));
				};
				};
			};

			resp.free;
			synth.set(\gate, 0, \glide, glide);

			// keep only strictly increasing points so the table can be inverted
			rows.do { |r|
				var lf = r[1].log2;
				if(clean.isEmpty or: { lf > (clean.last[1] + 1e-4) }) {
					clean.add([r[0], lf]);
				};
			};
			if(clean.size >= 2) {
				calVolts = clean.collect { |r| r[0] }.asArray;
				calLog2 = clean.collect { |r| r[1] }.asArray;
				this.report;
			} {
				"CVSynth: calibration failed (too few usable points). Check input level / wiring.".warn;
			};
			action.value(this);
		}
	}

	report {
		var mx, my, slope, icpt, res;
		if(calVolts.isNil) { "CVSynth: not calibrated".postln; ^this };
		mx = calVolts.mean;
		my = calLog2.mean;
		slope = ((calVolts - mx) * (calLog2 - my)).sum / (calVolts - mx).squared.sum;
		icpt = my - (slope * mx);
		res = (calLog2 - (icpt + (slope * calVolts))) * 1200;
		postf("CVSynth: % points, % oct/V, 0 V = % Hz, max deviation from straight line: % cents\n",
			calVolts.size, slope.round(1e-4), (2 ** icpt).round(0.01), res.abs.maxItem.round(0.1));
	}

	clearCalibration { calVolts = nil; calLog2 = nil }

	saveCalibration { |path|
		[calVolts, calLog2].writeArchive(path);
	}

	loadCalibration { |path|
		var a = Object.readArchive(path);
		calVolts = a[0];
		calLog2 = a[1];
		this.report;
	}
}
// CVSynth.sc -- a pattern-playable CV/gate voice for DC-coupled audio interfaces
//
// Pitch is sent as 1 V/oct, optional gate, plus any number of auxiliary CVs
// (filter cutoff, resonance, VCA level ...). Plays from Pbind/Pdef via the
// custom event type \cv, so \degree, \scale (incl. tunings), \octave, \root,
// \ctranspose, \detune, \freq, \midinote, \dur, \legato ... all work.
//
// Optional calibration: measures the oscillator through an audio input and
// builds a volts -> frequency table that is inverted on every note, which
// compensates for scale errors, offsets and non-linear tracking.
// Frequency is measured by counting waveform cycles over the whole window
// (sample-accurate edge times), not with Pitch.kr.

// CVSynth {
// 	var <>server, <pitchChan, <gateChan, <aux;
// 	var <>refFreq = 261.6256;   // frequency at 0 V (used until calibrated)
// 	var <>voltsPerUnit = 10;    // volts at digital 1.0 (ES-8, 9, and 10 == 10V; measure yours!)
// 	var <>gateVolts = 5;        // gate high level
// 	var <>retrigger = true;     // drop the gate between overlapping notes
// 	var <>gateDelay = 0.003;    // pitch leads gate by this much; also min gate-low time on retrigger
// 	var <glide = 0;
// 	var <synth, <defName;
// 	var <calVolts, <calLog2;
// 	var noteCount = 0, gateOpen = false;
//
// 	*initClass {
// 		Class.initClassTree(Event);
// 		Event.addEventType(\cv, {|server|
// 			SlcMod.sync(currentEnvironment);
// 			~cvsynth.playEvent(currentEnvironment);
// 		});
// 	}
//
// 	// pitchChan/gateChan: hardware output indices (0-based). gateChan may be nil.
// 	// aux: (key: (chan: 4, spec: ControlSpec(0, 1), volts: [0, 5]), ...)
// 	*new {|pitchChan = 0, gateChan, aux, server|
// 		^super.new.init(pitchChan, gateChan, aux, server)
// 	}
//
// 	init {|p, g, a, s|
// 		pitchChan = p;
// 		gateChan = g;
// 		aux = a ?? { () };
// 		server = s ?? { Server.default };
// 		defName = ("cvSynth" ++ UniqueID.next).asSymbol;
// 	}
//
// 	// ---- lifecycle -------------------------------------------------------
// 	start {
// 		var pc = pitchChan, gc = gateChan, auxDefs = aux, name = defName;
//
// 		if(synth.notNil) { synth.free };
//
// 		SynthDef(name, {
// 			var pitch = NamedControl.kr(\pitch, 0);
// 			var lagT = NamedControl.kr(\glide, 0);
//
// 			Out.ar(pc, Lag.ar(K2A.ar(pitch), lagT));
// 			if(gc.notNil) {
// 				Out.ar(gc, K2A.ar(NamedControl.kr(\gate, 0)));
// 			};
//
// 			auxDefs.keysValuesDo {|key, def|
// 				Out.ar(def.at(\chan), K2A.ar(NamedControl.kr(("aux_" ++ key).asSymbol, 0)));
// 			};
// 		}).add;
//
// 		^fork {
// 			server.sync;
// 			synth = Synth.tail(server, name, [\glide, glide]);
// 			synth.register(true);
// 			gateOpen = false;
// 		};
// 	}
//
// 	free {
// 		if(synth.notNil) { synth.free; synth = nil };
// 		gateOpen = false;
// 	}
//
// 	glide_ {|t|
// 		glide = t;
// 		if(synth.notNil) { synth.set(\glide, t) };
// 	}
//
// 	// ---- pattern helper --------------------------------------------------
// 	// ~vco.pbind(\degree, Pseq(...), \dur, 0.25, \cutoff, Pwhite(0.2, 0.9))
// 	pbind {|... args|
// 		^Pbind(*([\type, \cv, \cvsynth, this] ++ args))
// 	}
//
// 	// ---- pitch <-> voltage -----------------------------------------------
// 	// volts needed so that the oscillator actually sounds at freq
// 	voltsForFreq {|freq|
// 		var lf = freq.max(1e-3).log2;
// 		var v = if(calVolts.isNil) { lf - refFreq.log2 } { this.prInvert(lf) };
// 		^v.clip(voltsPerUnit.neg, voltsPerUnit)
// 	}
//
// 	// piecewise-linear inverse of the measured log2(freq) -> volts table,
// 	// extrapolating with the end segments
// 	prInvert {|lf|
// 		var n = calLog2.size, i, dx;
// 		i = (calLog2.indexOfGreaterThan(lf) ? (n - 1)).clip(1, n - 1);
// 		dx = calLog2[i] - calLog2[i - 1];
// 		^calVolts[i - 1] + ((lf - calLog2[i - 1]) * (calVolts[i] - calVolts[i - 1]) / dx)
// 	}
//
// 	auxName {|key| ^("aux_" ++ key).asSymbol }
//
// 	auxAmp {|def, val|
// 		var spec = (def.at(\spec) ? \unipolar).asSpec;
// 		var v = def.at(\volts) ? [0, 5];
//
// 		^spec.unmap(val).linlin(0, 1, v[0], v[1]) / voltsPerUnit
// 	}
//
// 	// ---- playing ---------------------------------------------------------
// 	playEvent {|ev|
// 		var freq, sust, lat, args, doGate, doRetrig, myId, clock, gAmp;
// 		if(synth.isNil or: { synth.isPlaying.not }) {
// 			"CVSynth: not started".warn;
// 		} {
// 			clock = thisThread.clock;
// 			gAmp = gateVolts / voltsPerUnit;
// 			args = [];
// 			ev.use {
// 				freq = ~detunedFreq.value.asArray.first;
// 				sust = ~sustain.value.asArray.first;   // beats
// 				lat = ~latency ?? { server.latency };
// 				doGate = gateChan.notNil and: { ~sendGate != false };
// 				doRetrig = ~retrig ?? { retrigger };
// 				args = args ++ [\pitch, this.voltsForFreq(freq) / voltsPerUnit];
// 				if(~glide.notNil) { args = args ++ [\glide, ~glide.value] };
// 				aux.keysValuesDo { |key, def|
// 					var val = currentEnvironment[key];
// 					if(val.notNil) {
// 						args = args ++ [this.auxName(key), this.auxAmp(def, val.value)];
// 					};
// 				};
// 			};
//
// 			noteCount = noteCount + 1;
// 			myId = noteCount;
// 			server.sendBundle(lat, synth.setMsg(*args));
//
// 			if(doGate) {
// 				if(gateOpen and: { doRetrig }) {
// 					server.sendBundle(lat, synth.setMsg(\gate, 0));
// 					server.sendBundle(lat + gateDelay, synth.setMsg(\gate, gAmp));
// 				} {
// 					if(gateOpen.not) {
// 						server.sendBundle(lat + gateDelay, synth.setMsg(\gate, gAmp));
// 					};
// 				};
// 				gateOpen = true;
// 				if(sust.isNumber and: { sust < inf }) {
// 					clock.sched(sust, {
// 						// only the most recent note closes the gate (legato-safe)
// 						if(myId == noteCount) {
// 							server.sendBundle(lat, synth.setMsg(\gate, 0));
// 							gateOpen = false;
// 						};
// 						nil
// 					});
// 				};
// 			};
// 		};
// 	}
//
// 	// manual control, e.g. ~vco.setAux(\cutoff, 0.5)
// 	setAux {|key, val|
// 		var def = aux.at(key);
// 		if(def.notNil and: { synth.notNil }) {
// 			synth.set(this.auxName(key), this.auxAmp(def, val));
// 		};
// 	}
//
// 	// ---- calibration -----------------------------------------------------
//
// 	// Feed the oscillator's audio output into hardware input inChan.
// 	// Open any VCA/filter by hand (or via gate with holdGate) and keep the
// 	// level steady. Sweeps vLo..vHi in `step` volts and measures frequency.
// 	// For each point it posts frequency, signal level and cycle count; if
// 	// nothing is found it tells you whether there was no signal at all or a
// 	// signal without usable cycles.
// 	// window: measuring time per point (need >= ~4 cycles, so very low
// 	// frequencies want a longer window). minAmp: signals weaker than 3x this are
// 	// ignored. maxFreq: frequencies above this are not trusted (default 0.35 * sample rate).
// 	calibrate { |inChan = 0, vLo = -2, vHi = 5, step = 0.25, settle = 0.35,
// 		window = 0.5, holdGate = true, minAmp = 0.005, maxFreq, action|
// 		if(synth.isNil or: { synth.isPlaying.not }) {
// 			"CVSynth: start the synth first".warn;
// 			^nil
// 		};
// 		^fork {
// 			var volts = (vLo, vLo + step .. vHi);
// 			var rows = List.new, vals = List.new, clean = List.new;
// 			var replyID = 7731, resp, fails = 0, found = false;
// 			// edge counting gets unreliable near Nyquist, so don't trust frequencies above this
// 			var maxF = maxFreq ?? { server.sampleRate * 0.35 };
// 			SynthDef(\cvCalListen, { |in = 0, reply = 7731, minAmp = 0.005|
// 				var sig = LeakDC.ar(SoundIn.ar(in), 0.999);
// 				var amp = Amplitude.kr(sig, 0.02, 0.3);
// 				var th = (amp * 0.4).max(minAmp); // absolute floor keeps noise from triggering
// 				var gate = Schmidt.ar(sig, th.neg, th); // hysteresis comparator
// 				var edge = HPZ1.ar(gate) > 0; // rising edges
// 				var cnt = PulseCount.ar(edge); // cycles so far
// 				var t = Sweep.ar(0, 1); // seconds since start
// 				var tLast = Latch.ar(t, edge); // time of the latest edge
// 				SendReply.kr(Impulse.kr(20), '/cvCalPitch',
// 				[A2K.kr(cnt), A2K.kr(tLast), amp], reply);
// 			}).add;
//
// 			server.sync;
//
// 			synth.set(\glide, 0);
// 			if(holdGate and: { gateChan.notNil }) {
// 				synth.set(\gate, gateVolts / voltsPerUnit);
// 			};
// 			resp = OSCFunc({ |msg|
// 				if(msg[2] == replyID) { vals.add([msg[3], msg[4], msg[5]]) };
// 			}, '/cvCalPitch', server.addr);
//
// 			"CVSynth: calibrating % points...".format(volts.size).postln;
// 			volts.do {|v|
// 				var node, f, cycles, amp, first, lastR;
// 				if(fails < 4) {
// 					synth.set(\pitch, v / voltsPerUnit);
// 					settle.wait;
// 					vals.clear;
// 					node = Synth(\cvCalListen, [
// 						\in, inChan,
// 						\reply, replyID,
// 						\minAmp, minAmp
// 					], server, \addToTail);
// 					0.25.wait; // let the level follower settle
// 					vals.clear;
// 					window.wait;
// 					node.free;
//
// 					if(vals.size >= 2) {
// 						first = vals.first;
// 						lastR = vals.last;
// 						cycles = lastR[0] - first[0];
// 						amp = vals.collect { |r| r[2] }.maxItem;
// 						if((cycles >= 4) and: { amp >= (minAmp * 3) } and: { lastR[1] > first[1] }
// 						and: { (cycles / (lastR[1] - first[1])) <= maxF }) {
// 							f = cycles / (lastR[1] - first[1]);
// 							rows.add([v, f]);
// 							fails = 0;
// 							found = true;
// 							postf("  % V -> % Hz   (level %, % cycles)\n",
// 							v.round(0.001), f.round(0.01), amp.round(0.001), cycles.asInteger);
// 						} {
// 							postf("  % V -> %  (level %, % cycles) skipped\n", v.round(0.001),
// 								if(amp < (minAmp * 3)) { "signal too weak" } {
// 									if(cycles >= 4) { "above measurable range" } { "no usable cycles" }
// 								},
// 							amp.round(0.0001), cycles.asInteger);
// 							if(found) { fails = fails + 1 };
// 							if(fails >= 4) { "  (signal lost, ending sweep)".postln };
// 						};
// 					} {
// 						postf("  % V -> no data received from the listener\n", v.round(0.001));
// 					};
// 				};
// 			};
//
// 			resp.free;
// 			synth.set(\gate, 0, \glide, glide);
//
// 			// keep only strictly increasing points so the table can be inverted
// 			rows.do {|r|
// 				var lf = r[1].log2;
// 				if(clean.isEmpty or: { lf > (clean.last[1] + 1e-4) }) {
// 					clean.add([r[0], lf]);
// 				};
// 			};
// 			if(clean.size >= 2) {
// 				calVolts = clean.collect { |r| r[0] }.asArray;
// 				calLog2 = clean.collect { |r| r[1] }.asArray;
// 				this.report;
// 			} {
// 				"CVSynth: calibration failed (too few usable points). Check input level / wiring.".warn;
// 			};
// 			action.value(this);
// 		}
// 	}
//
// 	report {
// 		var mx, my, slope, icpt, res;
// 		if(calVolts.isNil) { "CVSynth: not calibrated".postln; ^this };
// 		mx = calVolts.mean;
// 		my = calLog2.mean;
// 		slope = ((calVolts - mx) * (calLog2 - my)).sum / (calVolts - mx).squared.sum;
// 		icpt = my - (slope * mx);
// 		res = (calLog2 - (icpt + (slope * calVolts))) * 1200;
// 		postf("CVSynth: % points, % oct/V, 0 V = % Hz, max deviation from straight line: % cents\n",
// 		calVolts.size, slope.round(1e-4), (2 ** icpt).round(0.01), res.abs.maxItem.round(0.1));
// 	}
//
// 	clearCalibration { calVolts = nil; calLog2 = nil }
//
// 	saveCalibration {|path|
// 		[calVolts, calLog2].writeArchive(path);
// 	}
//
// 	loadCalibration {|path|
// 		var a = Object.readArchive(path);
// 		calVolts = a[0];
// 		calLog2 = a[1];
// 		this.report;
// 	}
// }