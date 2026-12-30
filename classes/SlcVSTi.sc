/*
A VST instrument for SLiCE, using the VSTPlugin extension
(https://github.com/Spacechild1/vstplugin).

  l.addSound(\polysix, SlcVSTi("Polysix"));
  l.vsti(\polysix).printParams;   // shows the event keys for the parameters

  Slc(\p,
      \sound, \polysix,
      \degree, Pseq([0, 2, 4, 7], inf),
      \dur, 0.25,
      \numVoices, 4,                         // like any MIDI instrument
      \filterCutoff, Pwhite(0.2, 0.9),       // a plugin parameter, 0 to 1
      \resonance, SlcMod(\lfo, { SinOsc.kr(0.1).range(0, 1) })
  ).play;

The plugin runs in a synth that is built from the same wrapper as the other
SLiCE sounds, so filter, delay, saturation, waveshaping and the sends work
as they do for the hardware inputs. Notes are played as MIDI with the
\bendMidi event type, which sends pitch bend on one channel per voice for
microtonal tunings.

Parameters:
Every parameter of the plugin becomes an event key. The key is the parameter
name written in camel case, "Filter Cutoff" -> \filterCutoff. If that name
is already used by SLiCE (\pan, \reverb, ...) it gets a vst prefix, \vstPan,
and if two parameters get the same key, the index is added. printParams
lists them all.
The value is a number from 0 to 1 (or a string for plugins that accept it),
or an SlcMod whose output is in the range 0 to 1. An SlcMod is mapped to the
parameter, so the plugin follows it continuously.
\vstProgram selects one of the plugin's programs.
\vstPreset loads a preset by name, index or file path (see loadPreset). Use it
for plugins whose own presets are not exposed as VST programs.
*/

SlcVSTi : SlcVSTPlugin {

	*defName { ^\slcVstInstrument }
	defName { ^\slcVstInstrument }

	// the synth that plays the plugin. Wrapped like the other SLiCE sounds,
	// so it has the same controls as the hardware input synths.
	*buildSynthDefs {
		SLiCE.buildSynthDefs(this.defName, { |freq, gate, atk, rel, buf, loop|
			var sig;
			sig = VSTPlugin.ar(nil, 2, id: \vsti);
			sig = FreqShift.ar(sig, freq.clip(0.0, 20000.0));
		}, \stereo);
	}

	// Called by SLiCE when the instrument is added, and again after Cmd-.
	// Creates the synth, opens the plugin and finds its parameters.
	start { |name, slc|
		var server = slc.server;

		ready = false;
		values.clear;
		mapped.clear;
		preset = nil;

		fork {
			this.prEnsureProbed(server);

			synth = Synth(this.defName, [
				\fxOut, SlcSends.instrumentBus(name).index,
				\out, slc.masterBus.index,
				\reverbOut, slc.reverbBus.index,
				\amp, 1.0,
				\done, 0
			], slc.synthGroup);
			slc.midiInstruments[name][\hwInputSynth] = synth;

			this.prOpen(slc, name);
		};
	}
}