package com.signal.receiver.ui.sender

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.signal.receiver.model.SignalType
import com.signal.receiver.ui.theme.Amber
import com.signal.receiver.ui.theme.DarkCard
import com.signal.receiver.ui.theme.Error
import com.signal.receiver.ui.theme.Success

@Composable
fun SenderScreen(viewModel: SenderViewModel = viewModel()) {
    val state by viewModel.ui.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Send Signal", style = MaterialTheme.typography.headlineMedium, color = Amber)

        OutlinedTextField(
            value = state.title,
            onValueChange = { viewModel.setTitle(it) },
            label = { Text("Title") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
        )

        OutlinedTextField(
            value = state.message,
            onValueChange = { viewModel.setMessage(it) },
            label = { Text("Message") },
            minLines = 3,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
        )

        Card(
            colors = CardDefaults.cardColors(containerColor = DarkCard),
            shape = RoundedCornerShape(12.dp),
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text("Signal Type", color = Amber, fontWeight = FontWeight.SemiBold)
                Spacer(modifier = Modifier.height(8.dp))
                TypeRow("Message Only", SignalType.message, state.type, viewModel::setType)
                TypeRow("Alarm Only", SignalType.alarm, state.type, viewModel::setType)
                TypeRow("Message + Alarm", SignalType.both, state.type, viewModel::setType)
            }
        }

        OutlinedTextField(
            value = state.targetDeviceId,
            onValueChange = { viewModel.setTargetDeviceId(it) },
            enabled = true,
            label = { Text("Target Device") },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
        )

        if (state.resultText.isNotBlank()) {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = if (state.isError)
                        Error.copy(alpha = 0.15f)
                    else
                        Success.copy(alpha = 0.15f)
                ),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(
                    state.resultText,
                    modifier = Modifier.padding(12.dp),
                    color = if (state.isError) Error else Success,
                )
            }
        }

        Button(
            onClick = { viewModel.send() },
            enabled = !state.sending,
            colors = ButtonDefaults.buttonColors(containerColor = Amber),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
        ) {
            Text(
                if (state.sending) "Sending…" else "SEND SIGNAL",
                color = Color.Black,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
private fun TypeRow(
    label: String,
    type: SignalType,
    selected: SignalType,
    onSelect: (SignalType) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected == type, onClick = { onSelect(type) })
        Text(label, color = MaterialTheme.colorScheme.onSurface)
    }
}
