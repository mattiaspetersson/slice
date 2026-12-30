# SLiCE
SLiCE is a Simplified Live Coding Environment, that provides a simplified framework for SuperCollider pattern interaction by adding useful default values and a streamlined SynthDef factory. It adds default values to Event's \note type; i.e., do not change the \type in the patterns you write within SLiCE.

In SLiCE, you write patterns using the class Slc, which is a wrapper for a Pdef holding a Pbind. The other main difference to working with regular patterns and events is the added \sound key, that automatically sets other necessary event keys for various types of instruments, added by means of the addSound method. From a user perspective, one does not have think about whether the sound is a sample, a synth function, a CV synth, an external MIDI instrument, or a VST instrument. Furthermore, everything is wrapped within a SynthDef providing waveshaping, beat-synced delay, resonant highpass and lowpass filters, beat-synced vibrato (FM) and tremolo (AM), saturation, and auxiliary outputs for sending to a user-defined effects layer, and a readily available reverb in the master synth. Almost all values are clipped to stay within sane ranges and to avoid unintended sonic explosions. The master synth also contains a Limiter to further protect your ears.

A generalized modulation system, independent of the events produced by the patterns, is also included. The main class is SlcMod, and the system is based upon the concept of using Ndef's as modulators in patterns. Since a \sound in SLiCE can be different types of instruments (internal synths, midi instruments, CV controlled synths, samples, etc), the system automatically takes the receiver of the modulator into account, and either presents itself as a server-side signal or a lang-side data stream. The class handling modulators is called SlcMod, and it is used both for filtering and formatting modulators into their proper format, and to create the actual modulators (see the example below, and the docs for more info).

## Installation
1. Install [SuperCollider](https://supercollider.github.io/)
2. Install [SC3Plugins](https://supercollider.github.io/sc3-plugins/)
3. Install [VSTPlugin](https://git.iem.at/pd/vstplugin/-/releases)
4. Clone or download this repository and place it into the Extensions folder of your application support directory. Run the following line in SuperCollider to open the folder:

    ```Platform.userAppSupportDir.openOS;```

5. Recompile SuperCollider's class library. (Language->Recompile class library)

Or:
Install using the Quarks system by running this line in SuperCollider:

```Quarks.install(https://github.com/mattiaspetersson/slice.git);```

Now try the example below.

## Example
```
l = SLiCE(); // enter SLiCE

(
l.bpm(72); // set the tempo in beats per minute
l.master(\revTime, 3); // set the reverb decay time (0.1 - inf)
l.master(\saturation, 4); // set the master saturation amount (1 - 99)

Slc(\a,
    \sound, Prand([\sine, \pulse], inf),
    \ctranspose, Prand([0, -12, 12], inf),
    \note, Prand([0, 3, 5, 8, 10], inf),
    \rel, 3,
    \atk, 0.66,
    \tremolo, 0.5,
    \tremoloRate, Pwhite(1, 8),
    \shaper, 1.0,
    \shaperBufA, 1,
    \shaperBufB, Pwhite(0, 7),
    \shaperMorph, SlcMod(\morph, {SinOsc.ar(0.9)}),
    \shaperWarp, Pmeanrand(1.0, 8.0),
    \delay, 0.2,
    \reverb, 0.3,
    \amp, Pseq([0.2, 0.15, 0.1] * 0.8, inf),
    \dur, 0.25,
    \prob, 0.4
).play;
)

Pdef(\a).stop;
```
