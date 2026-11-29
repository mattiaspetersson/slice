Slc {
	*new {|key ...args|
		^Pdef(key, Pbind(*args));
	}

	*stop {
		Pdef.all.keysValuesDo{|k, v| v.stop};
	}
}