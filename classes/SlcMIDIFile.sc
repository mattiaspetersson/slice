/*
Reads a standard MIDI file (with SimpleMIDIFile, from the wslib quark) and turns
its notes into patterns that can be used as a Cantus Firmus (see SlcCFPlayer), or
be played as they are.

  m = SlcMIDIFile("~/Music/chords.mid");
  m.info;                                        // posts the tracks and channels

  l.addCtrl(\cf1, \cf, m.pattern(repeats: inf)); // one voice for each track

  Slc(\a, \degree, Pseq((0..7), inf), \dur, 0.25,
      \scale, SlcCF(\cf1, \midinote, { |n| n.mod(12).asSet.asArray.sort }, which: \held)
  ).play(quant: 4);

Times are in beats (quarter notes), as written in the file. Tempo changes in the
file are ignored by default: the tempo is up to the clock (m.tempo is the first tempo of
the file in bpm, for TempoClock.default.tempo = m.tempo / 60). With pattern(tempo: true)
the cantus firmus also sets the tempo of SLiCE's clock as the file says, see tempoMap.

Every event of a voice has the keys
  \midinote  the note number (an array for a chord)
  \note      the same, relative to middle C (midinote - 60)
  \amp       the velocity / 127 (an array for a chord)
  \dur       the time to the next event, and \sustain, the length of the note, both in beats
  \track, \channel
Notes that start within tolerance of each other (beats, 0.02 by default) are one chord.
Gaps are rests: the notes are \rest, which SlcCFPlayer ignores.
*/

SlcMIDIFile {
	var <path, <division, <notes, <length, <tempo, <tempoMap;
	var <>tolerance = 0.02;

	// barLength: the length (beats) of the pattern is rounded up to a whole number
	// of these, so that a loop keeps the bars of the file
	*new { |path, barLength = 4|
		^super.new.init(path, barLength)
	}

	init { |argPath, barLength|
		var m, ends;

		path = argPath.standardizePath;
		if(File.exists(path).not) {
			("SlcMIDIFile: file not found:" + path).warn;
			^nil
		};
		if(\SimpleMIDIFile.asClass.isNil) {
			"SlcMIDIFile needs the wslib quark (SimpleMIDIFile)".warn;
			^nil
		};

		m = SimpleMIDIFile.read(path);
		if(m.timeMode != \ticks) { m.timeMode = \ticks };
		division = m.division;
		tempo = m.tempo;

		// [[beat, bpm], ...], starting at beat 0
		tempoMap = (m.tempoMap ? []).collect { |tb| [tb[0] / division, tb[1]] };
		if(tempoMap.isEmpty or: { tempoMap[0][0] > 0 }) {
			tempoMap = [[0, tempo ? 120]] ++ tempoMap;
		};

		// [track, absTime, \noteOn, channel, note, velo, dur, upVelo]
		notes = m.noteSustainEvents(nil, nil).collect { |e|
			(
				track: e[0],
				time: e[1] / division,
				channel: e[3],
				note: e[4],
				vel: e[5],
				dur: e[6] / division
			)
		};

		ends = notes.collect { |n| n[\time] + n[\dur] };
		length = if(ends.isEmpty) { 0 } { (ends.maxItem / barLength).ceil * barLength };

		^this
	}

	// Post the tracks and channels that have notes
	info {
		var groups = this.prGroups(\both, nil, nil);

		("SlcMIDIFile:" + path).postln;
		("  tempo" + tempo + "bpm,  length" + length + "beats,"
			+ notes.size + "notes").postln;
		groups.keys.asArray.sort.do { |id|
			var ns = groups[id];
			("  track" + ns[0][\track] + " channel" + ns[0][\channel]
				+ ":" + ns.size + "notes, from" + ns.collect { |n| n[\note] }.minItem
				+ "to" + ns.collect { |n| n[\note] }.maxItem).postln;
		};
	}

	/*
	A Ppar with a voice (a Pbind) for each group of notes.
	split     how the notes are divided into voices:
	            \track (default), \channel, \both (each track and channel), or \all (one voice)
	tracks    only these tracks (a number or an array), nil for all
	channels  only these channels, nil for all
	repeats   of the whole thing, inf for a loop
	tempo     if true, a last voice with the tempo changes of the file is added. Its events
	          have the key \setTempo (bpm), which SlcCFPlayer applies to the tempo of
	          SLiCE's clock. Default false: the tempo of the file is ignored. Only a
	          cantus firmus reacts to \setTempo, so the pattern can still be played as it is.
	*/
	pattern { |split = \track, tracks, channels, repeats = 1, tempo = false|
		var groups = this.prGroups(split, tracks, channels);
		var voices = groups.keys.asArray.sort.collect { |id| this.prVoice(groups[id]) };

		if(voices.isEmpty) {
			"SlcMIDIFile: no notes found".warn;
			^Pbind(\midinote, \rest, \dur, max(length, 4))
		};

		if(tempo) { voices = voices.add(this.prTempoVoice) };

		^Ppar(voices, repeats)
	}

	// ---------- private ----------

	prGroups { |split, tracks, channels|
		var groups = IdentityDictionary.new;

		notes.do { |n|
			var ok = (tracks.isNil or: { tracks.asArray.includes(n[\track]) })
			and: { channels.isNil or: { channels.asArray.includes(n[\channel]) } };

			if(ok) {
				var id = switch(split,
					\track, { n[\track] },
					\channel, { n[\channel] },
					\both, { n[\track] * 16 + n[\channel] },
					{ 0 }
				);
				groups[id] = groups[id] ? List.new;
				groups[id].add(n);
			};
		};

		^groups
	}

	// a voice that holds the tempo changes, as bpm in \setTempo
	prTempoVoice {
		var durs = tempoMap.collect { |tb, i|
			if(i < (tempoMap.size - 1)) { tempoMap[i + 1][0] - tb[0] } { max(length - tb[0], 0) }
		};

		^Pbind(
			\setTempo, Pseq(tempoMap.collect { |tb| tb[1] }, 1),
			\dur, Pseq(durs, 1)
		)
	}

	// a Pbind from a list of notes: chords are made of notes that start together
	prVoice { |ns|
		var sorted = ns.asArray.sort { |a, b| a[\time] <= b[\time] };
		var chords = List.new, chord;
		var midi = List.new, rel = List.new, amp = List.new, sus = List.new, dur = List.new;
		var first = sorted.first[\time];

		sorted.do { |n|
			if(chord.notNil and: { (n[\time] - chord[0][\time]) <= tolerance }) {
				chord.add(n)
			} {
				chord = List[n];
				chords.add(chord);
			};
		};

		// a rest before the first note
		if(first > tolerance) {
			midi.add(\rest); rel.add(\rest); amp.add(0); sus.add(first); dur.add(first);
		};

		chords.do { |c, i|
			var start = c[0][\time];
			var next = if(i < (chords.size - 1)) { chords[i + 1][0][\time] } { length };
			var pitches = c.collect { |n| n[\note] };
			var vels = c.collect { |n| n[\vel] / 127 };
			var single = c.size == 1;

			midi.add(if(single) { pitches[0] } { pitches.asArray });
			rel.add(if(single) { pitches[0] - 60 } { pitches.asArray - 60 });
			amp.add(if(single) { vels[0] } { vels.asArray });
			sus.add(c.collect { |n| n[\dur] }.maxItem);
			dur.add(max(next - start, 0));
		};

		^Pbind(
			\midinote, Pseq(midi.asArray, 1),
			\note, Pseq(rel.asArray, 1),
			\amp, Pseq(amp.asArray, 1),
			\sustain, Pseq(sus.asArray, 1),
			\dur, Pseq(dur.asArray, 1),
			\track, sorted.first[\track],
			\channel, sorted.first[\channel]
		)
	}
}