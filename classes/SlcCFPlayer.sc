/*
A Cantus Firmus (CF) for SLiCE: a pattern that runs on its own and only keeps
values, which other patterns read when their events are played. It is used to
make several patterns follow the same chord changes, scales and so on.

  SlcCFPlayer(\cf1, Pbind(
      \val, Pseq([[0, 3, 5, 7], [-2, 2, 4, 8, 9], [2, 5, 6, 19]], inf),
      \dur, 8
  ), quant: 4);

  Slc(\a, \degree, Pseq((0..7), inf), \scale, SlcCF(\cf1, \val), \dur, 0.25).play(quant: 4);

The events of the pattern are never played, so the pattern doesn't need a type.
It can have any keys, and each key can be read separately with SlcCF.
Each event stays the current one until the next event starts, and the
pattern also looks one event ahead, which can be read with which: \next.

The pattern can also be a Ppar or Ptpar of several patterns, such as one Pbind for
each voice (or a MIDI file turned into patterns). Each of its patterns is a voice,
numbered from 0, and all of them are kept at once:

  SlcCFPlayer(\cf1, Ppar([
      Pbind(\note, Pseq([0, 3, 5], inf), \dur, 4, \legato, 1),
      Pbind(\note, Pseq([7, 10], inf), \dur, 6, \legato, 1)
  ]));

  \scale, SlcCF(\cf1, \note, { |n| n.asSet.asArray.sort }, which: \held)   // all that sound
  \scale, SlcCF(\cf1, \note, voice: 1)                                    // one voice

SLiCE.addCtrl(name, \cf, pattern) makes one of these (see SLiCE). Cmd-. stops it
like any pattern; its values stay, and it starts again from the beginning (unless
SlcCFPlayer.autoRestart is false, then play starts it again). Slc.stop leaves it running.

Tempo: an event with the key \setTempo (in bpm) sets the tempo of SLiCE's clock (or, if
there is none, of the clock of the cantus firmus) when it is reached. Without that key,
the tempo is never touched. SlcMIDIFile makes such events with pattern(tempo: true).

Timing:
quant synchronises the start to the clock, like the quant of any pattern. A
CF event is processed a little before the beat (lead) that it belongs to, so
that the events of other patterns that start on the same beat see the new
values and not the old ones. With quant nil it starts at once.
*/

SlcCFPlayer {
	classvar <all;               // name -> SlcCFPlayer
	classvar <>lead = 0.0078125; // beats (1/128) that a synchronised CF is ahead of the beat
	classvar <>autoRestart = true; // restart the cantus firmi that were running after Cmd-.

	var <name, <pattern, <quant;
	var <current, <upcoming;     // the events that are current and next
	var voices;                  // voice -> [latest event, beat it started on]
	var upcomingVoices;          // voice -> the event that comes next in that voice
	var clock;                   // the clock the pattern runs on
	var <>action;                // optional function, called with each new current event
	var <pdefKey;
	var wantPlaying = false;     // true from play until stop or free

	*initClass {
		all = IdentityDictionary.new;
		CmdPeriod.add({
			if(autoRestart) {
				all.do { |cf|
					if(cf.wantsToPlay) { { cf.prResume }.defer(0.3) };
				};
			};
		});
	}

	*at { |name| ^all[name] }

	// Define a CF. An existing CF with the same name is replaced.
	*new { |name, pattern, quant = 4, play = true|
		name = name.asSymbol;
		all[name] !? { |old| old.free };
		^super.newCopyArgs(name, pattern, quant).init(play)
	}

	init { |play|
		voices = IdentityDictionary.new;
		upcomingVoices = IdentityDictionary.new;
		pdefKey = ("slcCF_" ++ name).asSymbol;
		all[name] = this;
		Pdef(pdefKey, this.prSource);
		if(play) { this.play };
	}

	// Start the pattern. Does nothing if it is running.
	play {
		// after stop it is started in the same way as after Cmd-., since the Pdef
		// can still count as playing then
		if(wantPlaying.not or: { this.isPlaying.not }) {
			wantPlaying = true;
			Pdef(pdefKey).stop;
			this.prStart;
		};
	}

	// Stop the pattern. The values stay as they were.
	stop {
		wantPlaying = false;
		Pdef(pdefKey).stop;
	}

	// Stop it, forget the values, and start it again from the beginning
	restart {
		this.stop;
		current = nil;
		upcoming = nil;
		voices.clear;
		upcomingVoices.clear;
		Pdef(pdefKey, this.prSource);
		this.play;
	}

	isPlaying {
		^Pdef(pdefKey).isPlaying
	}

	// replace the pattern while it is running
	pattern_ { |newPattern|
		pattern = newPattern;
		Pdef(pdefKey, this.prSource);
	}

	free {
		wantPlaying = false;
		Pdef(pdefKey).clear;
		if(all[name] === this) { all.removeAt(name) };
		current = nil;
		upcoming = nil;
		voices.clear;
		upcomingVoices.clear;
	}

	/*
	The value of a key, or default. which is
	  \current  the latest event (of the voice, if one is given)
	  \next     the event that comes after it. With a voice, the next event of that voice;
	            without, the next event of any voice
	  \all      an array with the value of the latest event of every voice
	  \held     the same, but only of the events that are still sounding, that is
	            started less than their sustain ago. Rests are left out.
	A pattern that is a Ppar (or Ptpar) of several patterns has a voice for each
	pattern, numbered from 0 in the order they are in. A voice can also be named
	by an event itself, with the key cfVoice.
	*/
	get { |key = \val, which = \current, default, voice|
		var v = case
		{ which == \next } {
			(if(voice.isNil) { upcoming } { upcomingVoices[voice] }) !? { |ev| this.prOwn(ev, key) }
		}
		{ which == \all } { this.prCollect(key, false) }
		{ which == \held } { this.prCollect(key, true) }
		{ voice.notNil } { voices[voice] !? { |entry| this.prOwn(entry[0], key) } }
		{ this.prLatest(key) };

		^v ? default
	}

	// true if it has been started and not stopped by stop or free (Cmd-. does not change it)
	wantsToPlay { ^wantPlaying }

	// ---------- private ----------

	prStart {
		Pdef(pdefKey).play(
			quant: if(quant.isNil) { 0 } { Quant(quant, lead.neg) }
		);
	}

	// after Cmd-.: start again, from the beginning of the pattern. The values stay until
	// the first event
	prResume {
		if(wantPlaying and: { all[name] === this }) {
			Pdef(pdefKey).stop;
			this.prStart;
		};
	}

	// Every voice (each pattern of a Ppar or Ptpar, or the pattern itself) is
	// read by its own stream, one event ahead, and the voices are merged here in
	// time. The events are never played: only the time is kept, with rests.
	prSource {
		^Prout { |inval|
			var pat = pattern, list, reps, n = 0, states, now, st, ev, id, tEnd;

			clock = thisThread.clock;
			list = case
			{ pat.isKindOf(Ptpar) } { pat.list.clump(2) }
			{ pat.isKindOf(Ppar) } { pat.list.collect { |p| [0, p] } }
			{ [[0, pat]] };
			reps = if(pat.isKindOf(Ppar)) { pat.repeats } { 1 };
			if(reps.isNumber.not) { reps = 1 };

			while { n < reps } {
				states = list.collect { |tp, i|
					var s = (stream: tp[1].asStream, t: tp[0], id: i);
					s[\nxt] = s[\stream].next(inval);
					upcomingVoices[i] = s[\nxt];
					s
				};
				upcoming = this.prPick(states) !? { |s| s[\nxt] };
				now = 0;

				while { (st = this.prPick(states)).notNil } {
					if(st[\t] > now) {
						inval = Event.silent(st[\t] - now).yield;
						now = st[\t];
					};
					ev = st[\nxt];
					id = ev[\cfVoice] ? st[\id];
					st[\nxt] = st[\stream].next(inval);
					st[\t] = st[\t] + (ev.delta ? 0);

					current = ev;
					voices[id] = [ev, thisThread.beats];
					ev[\setTempo] !? { |bpm| this.prSetTempo(bpm) };
					upcomingVoices[id] = st[\nxt];
					upcoming = this.prPick(states) !? { |s| s[\nxt] };
					this.changed(\cf, ev);
					action.value(ev);
				};

				// the end of the longest voice
				tEnd = states.collect { |s| s[\t] }.maxItem;
				if(tEnd > now) { inval = Event.silent(tEnd - now).yield };
				n = n + 1;
			};

			upcoming = nil;
			upcomingVoices.clear;
		}
	}

	// a CF event with \setTempo (bpm) sets the tempo of SLiCE's clock, or else that of this CF
	prSetTempo { |bpm|
		var clk = SLiCE.instance !? { |s| s.tempoClock } ? clock;
		if(bpm.isNumber and: { bpm > 0 } and: { clk.notNil }) { clk.tempo = bpm / 60 };
	}

	// the value of a key in the event itself. The parent event is not looked at:
	// it has a default (mostly a function) for keys such as \midinote and \amp, which an
	// event of another voice, such as the tempo changes of a MIDI file, does not have
	prOwn { |ev, key|
		^ev.copy.parent_(nil)[key]
	}

	// the value of the voice whose latest event has the key, and started last
	prLatest { |key|
		var best, bestTime = -inf;
		voices.do { |entry|
			var v = this.prOwn(entry[0], key);
			if(v.notNil and: { entry[1] >= bestTime }) { best = v; bestTime = entry[1] };
		};
		^best
	}

	// the voice that has the next event (the first one if they are at the same time)
	prPick { |states|
		var best;
		states.do { |s|
			if(s[\nxt].notNil and: { best.isNil or: { s[\t] < best[\t] } }) { best = s };
		};
		^best
	}

	// the values of the voices in the order of their numbers. Rests are left out.
	// With heldOnly, so are voices whose latest event has ended.
	prCollect { |key, heldOnly|
		var vals = List.new;
		var now = if(clock.isNil) { 0 } { clock.beats };

		voices.keys.asArray.sort.do { |id|
			var entry = voices[id];
			var ev = entry[0];
			var v = this.prOwn(ev, key);
			var sus, ok = true;

			if(v.notNil) {
				v = v.asArray.flat.reject { |x| x === \rest or: { x.isKindOf(Rest) } };
				if(heldOnly) {
					sus = try { ev.use { ~sustain.value } } ? ev[\dur] ? 0;
					ok = now < (entry[1] + sus.asArray.maxItem - 1e-6);
				};
				if(ok and: { v.notEmpty }) { vals.addAll(v) };
			};
		};

		^if(vals.isEmpty) { nil } { vals.asArray }
	}
}