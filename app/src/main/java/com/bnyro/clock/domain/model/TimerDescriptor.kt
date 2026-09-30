package com.bnyro.clock.domain.model

import android.os.Parcelable
import androidx.compose.runtime.mutableStateOf
import kotlinx.parcelize.Parcelize
import java.util.UUID

@Parcelize
data class TimerDescriptor(
    var id: Int = 0,
    var currentPosition: Int = 0,
    var uuid: String = UUID.randomUUID().toString(),
) : Parcelable {
    fun asScheduledObject(): TimerObject {
        return TimerObject(
            id = id,
            currentPosition = mutableStateOf(currentPosition),
            uuid = uuid,
        )
    }
}