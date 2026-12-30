/*
Finds the effects in SLiCE that are objects instead of functions: VST
effects (SlcVSTFx) and external effects (SlcExternalFx). Both can be started
with start(name, slc) and closed with free, which also removes fx[name].
*/

SlcFx {
	*at { |name|
		^SlcVSTFx.at(name) ?? { SlcExternalFx.at(name) }
	}

	*isFx { |obj|
		^(obj.isKindOf(SlcVSTFx) or: { obj.isKindOf(SlcExternalFx) })
	}
}
