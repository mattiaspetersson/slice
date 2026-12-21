Slc {
	*new { |key ...args|
		^Pdef(key, Pcollect({|ev| SlcMod.resolve(ev, 16)}, Pbind(*args)));
	}

	*stop {
		Pdef.all.keysValuesDo { |k, v| v.stop };
	}
}