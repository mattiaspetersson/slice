/*
A reference to a value of a Cantus Firmus (see SlcCFPlayer), for use in Slc
patterns. It is replaced by the value as each event leaves the pattern, so
the value is the one that is current at the time the event is played.

  \scale, SlcCF(\cf1, \val)
  \ctranspose, SlcCF(\cf1, \root, { |r| r - 60 }, 0)
  \degree, Pseq((0..7), inf), \scale, SlcCF(\cf1)

name      the name of the CF
key       the key of the CF's event to read, \val by default
func      optional function that gets the value and returns what is used
default   used when the CF has no value yet (or the key is missing).
          The function is not applied to it.
which     \current (default), or
            \next   the event that comes after
            \all    the values of the latest event of every voice, as one flat array
            \held   the same, but only the voices whose event is still sounding
                    (not ended: its sustain, which is legato * dur unless set).
                    Rests are left out. Use \legato, 1 to hold events for their whole length.
voice     read one voice only (the number of the pattern in a Ppar, from 0)

Any key of an Slc event can be a SlcCF, except \manual, which is read before
the event is resolved.
*/

SlcCF {
	var <name, <key, <func, <default, <which, <voice;

	*new { |name, key = \val, func, default, which = \current, voice|
		^super.newCopyArgs(name.asSymbol, key.asSymbol, func, default, which, voice)
	}

	// the value now
	value {
		var player = SlcCFPlayer.at(name);
		var v = player !? { player.get(key, which, nil, voice) };

		if(v.isNil) { ^default };
		if(func.notNil) { ^func.value(v) };
		^v
	}

	// for Pbind and other patterns that are not made by Slc. The value is read when the
	// pattern is asked for the next event, which can be before it is played
	pfunc {
		^Pfunc { this.value }
	}

	// Replace the SlcCF objects in an event with their values
	*resolve { |event|
		var keys = List.new;

		event.keysValuesDo { |k, v|
			if(v.isKindOf(SlcCF)) { keys.add(k) };
		};
		keys.do { |k| event[k] = event[k].value };

		^event
	}
}