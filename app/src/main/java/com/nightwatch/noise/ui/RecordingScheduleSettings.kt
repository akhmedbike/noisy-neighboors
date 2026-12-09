package com.nightwatch.noise.ui

import android.app.TimePickerDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nightwatch.noise.core.RecordingSchedule
import com.nightwatch.noise.util.Fmt
import com.nightwatch.noise.util.interfaceText

@Composable
fun RecordingScheduleSettings(vm: MainViewModel, schedule: RecordingSchedule) {
    val context = LocalContext.current
    val ready by vm.scheduleReady.collectAsStateWithLifecycle()
    val start = interfaceText("Start", "Начало")
    val end = interfaceText("Stop", "Окончание")

    SwitchRow(interfaceText("Record on a daily schedule", "Записывать по расписанию каждый день"), schedule.enabled) { enabled ->
        vm.saveRecordingSchedule { it.copy(enabled = enabled) }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = {
            TimePickerDialog(context, { _, hour, minute -> vm.saveRecordingSchedule { it.copy(startMinute = hour * 60 + minute) } },
                schedule.startMinute / 60, schedule.startMinute % 60, true).show()
        }, modifier = Modifier.weight(1f)) { Text("$start · ${Fmt.minuteOfDay(schedule.startMinute)}") }
        OutlinedButton(onClick = {
            TimePickerDialog(context, { _, hour, minute -> vm.saveRecordingSchedule { it.copy(endMinute = hour * 60 + minute) } },
                schedule.endMinute / 60, schedule.endMinute % 60, true).show()
        }, modifier = Modifier.weight(1f)) { Text("$end · ${Fmt.minuteOfDay(schedule.endMinute)}") }
    }
    SmallText(interfaceText(
        "Uses the recorder’s local time. If the stop time is earlier, recording stops the next morning.",
        "По местному времени телефона. Если окончание раньше начала, запись остановится на следующий день.",
    ))
    if (schedule.enabled && !ready) {
        OutlinedButton(onClick = vm::requestRecordingStart) { Text(interfaceText("Activate schedule", "Активировать расписание")) }
    }
}
