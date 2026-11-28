/*
Adapter class for SLiCE, for plugging in Ndef's into non-control inputs of patterns.
I.e., for use with MIDI instruments and lang-side lfo:s.
*/

SlcMod {
	var <key, func, rate;
	var server, <ndef, <ndefBus, reader, responder, <replyID, <oscKey;
	var <>consumers;
	classvar <all;

	*initClass {
		all = IdentityDictionary.new;
	}

	*new {|key, func, rate = 30|
		var existing;
		key = key.asSymbol;
		existing = all[key];
		if(existing.isNil) {
			^super.newCopyArgs(key, func, rate).init;
		}{
			^existing.updateNdef(key, func);
		};
	}

	init {
		all[key] = this;
		consumers = List.new;
		server = SLiCE.instance.server ? Server.default;
		replyID = UniqueID.next;
		oscKey = ("SlcMod_" ++ replyID).asSymbol;

		// maybe we want SlcMod to be aware of it's pattern context?
		// I.e., to be able to separate a \panMod used in one pattern from another?
		// Or do we want this to be a user responsibility?

		ndef = Ndef(key, func);
		ndefBus = ndef.bus;

		fork{
			server.sync;

			reader = Synth.after(ndef.group, \slcModReader, [
				\bus, ndefBus,
				\replyID, replyID,
				\rate, rate
			]);
		};
	}

	updateNdef {|k, f|
		key = k;
		func = f;
		ndef = Ndef(key, func);
		ndefBus = ndef.bus;
	}

	free {
		reader.free;
		OSCdef(oscKey).free;
		Ndef(key).free;
		all[key] = nil;
	}

	*remove {|consumer|
		// remove this SlcMod from a consuming pattern key
		// NOTE: does currently work when switching between different types of instruments (i.e. midi and samples)
		SlcMod.all.keysValuesDo{|slcModKey, slcMod|
			if(slcMod.notNil and: {slcMod.consumers.includes(consumer)}) {
				slcMod.free;
			};
		};
	}

	*synthMod {|envir, key, defaultValue = 0|
		switch(envir[key].class,
			Nil, {
				SlcMod.remove(key);
				^defaultValue
			},

			SlcMod, {
				envir[key].consumers.add(key);
				^envir[key].ndef.asMap;
			},

			{
				SlcMod.remove(key);
				^envir[key];
			}
		);
	}

	*midiMod {|envir, key, ccNum, defaultValue = 0|
		var instr, chan;
		var slcMod, id, oscKey;

		instr = SLiCE.instance.midiInstruments[envir[\sound]][\midiOut];
		chan = envir[\chan];

		switch(envir[key].class,
			Nil, {
				SlcMod.remove(key);
				instr.control(
					chan,
					ccNum,
					defaultValue
				);
			},

			SlcMod, {
				envir[key].consumers.add(key);

				slcMod = envir[key];
				id = slcMod.replyID;
				oscKey = slcMod.oscKey;

				OSCdef(oscKey, {|msg|
					if(msg[2] == id) {
						instr.control(
							chan,
							ccNum,
							msg[3]
						);
					};
				}, '/slcMod');
			},

			{
				SlcMod.remove(key);
				instr.control(
					chan,
					ccNum,
					envir[key]
				);
			}
		);
	}

	*buildSynthDefs {
		// OSC SlcMod Reader SynthDef.
		SynthDef(\slcModReader, {|bus = 0, replyID = 0, rate = 30|
			var sig = In.ar(bus, 1);

			SendReply.ar(
				Impulse.ar(rate),
				'/slcMod',
				sig,
				replyID
			);
		}).add;
	}
}