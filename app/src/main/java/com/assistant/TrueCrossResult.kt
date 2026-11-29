package com.assistant

import com.assistant.runtime.PassMode

data class TrueCrossResult(val targetX:Float,val targetY:Float,val confidence:Float,val mode: PassMode = PassMode.DIRECT_TO_TARGET)
