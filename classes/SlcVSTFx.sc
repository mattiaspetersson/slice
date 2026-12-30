/*
A VST effect for SLiCE, using the VSTPlugin extension
(https://github.com/Spacechild1/vstplugin).

  l.addFx(\room, SlcVSTFx("ValhallaRoom"));
  l.vstFx(\room).printParams;   // shows the event keys for the parameters

  Slc(\p,
      \sound, \polysix,
      \degree, Pseq([0, 2, 4, 7], inf),
      \room, 0.4,                             // the send level, like any effect
      \roomMix, 0.5,                          // a plugin parameter, 0 to 1
      \roomDecay, SlcMod(\lfo, { SinOsc.kr(0.05).range(0.2, 0.8) })
  ).play;

The plugin runs in a synth in the effects group. It reads the effect bus of
the name that was given to addFx, so the send levels of SlcSends work as they
do for any other effect, and the output goes to the master.

Parameters:
The keys of an effect start with the name of the effect, because the events
of every pattern reach every effect: "Dry/Wet" in an effect called \room
becomes \roomDryWet. Otherwise parameters work as in SlcVSTi: a number from 0
to 1, or an SlcMod with the output range 0 to 1. Unlike the controls of other
effects, a parameter that is not in an event keeps its value, since the
default of a plugin parameter is not known.
\roomProgram selects a program and \roomPreset loads a preset, for an effect
called \room.
*/

SlcVSTFx : SlcVSTPlugin {
	classvar instances; // effect name -> SlcVSTFx

	var fxName;  // the name the effect was added with
	var host;    // the SLiCE instance

	*initClass {
		instances = IdentityDictionary.new;
	}

	*defName { ^\slcVstFx }
	defName { ^\slcVstFx }

	*at { |name| ^instances[name] }

	// called from the parent event of Slc for every event
	*setFromEvent { |envir|
		instances.do { |f| f.setFromEvent(envir) };
	}

	*resyncAll {
		instances.do { |f| f.resync };
	}

	*buildSynthDefs {
		SynthDef(this.defName, { |in, out|
			var input = LeakDC.ar(In.ar(in, 2));
			var sig = VSTPlugin.ar(input, 2, id: \vsti);
			sig = Sanitize.ar(sig);
			Out.ar(out, sig);
		}).add;
	}

	presetKey { ^(fxName.asString ++ "Preset").asSymbol }
	programKey { ^(fxName.asString ++ "Program").asSymbol }

	// \room + "dryWet" -> \roomDryWet
	prFinalKey { |key|
		var str = key.asString;
		^(fxName.asString ++ str[0].toUpper.asString ++ str.drop(1)).asSymbol
	}

	// Called by SLiCE when the effect is added, and again after Cmd-.
	// Creates the synth, opens the plugin and finds its parameters.
	start { |name, slc|
		var server = slc.server;

		fxName = name;
		host = slc;
		ready = false;
		values.clear;
		mapped.clear;
		preset = nil;
		instances[name] = this;

		fork {
			// make sure the server has the synth definition, whatever was done at startup
			SlcVSTFx.buildSynthDefs;
			server.sync;

			this.prEnsureProbed(server);

			synth = Synth(this.defName, [
				\in, SlcSends.effectBus(name).index,
				\out, slc.masterBus.index
			], slc.fxGroup);
			slc.fx[name] = synth;

			this.prOpen(slc, name);
		};
	}

	free {
		var s = synth;
		super.free;
		host !? { |h|
			if(h.fx[fxName] === s) { h.fx.removeAt(fxName) };
		};
		if(instances[fxName] === this) { instances.removeAt(fxName) };
	}
}