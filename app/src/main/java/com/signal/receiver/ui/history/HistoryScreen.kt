package com.signal.receiver.ui.history

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.signal.receiver.model.Signal
import com.signal.receiver.ui.theme.Amber
import com.signal.receiver.ui.theme.DarkCard
import com.signal.receiver.ui.theme.Error
import com.signal.receiver.ui.theme.Info
import com.signal.receiver.ui.theme.Success
import com.signal.receiver.util.Extensions

@Composable
fun HistoryScreen(viewModel: HistoryViewModel = viewModel()) {
    val items by viewModel.history.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Signal History", style = MaterialTheme.typography.headlineMedium, color = Amber)

        if (items.isEmpty()) {
            Text(
                "No signals received yet. Send one from the Sender tab to test.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // v1.21.7: defensive second layer — the history store now
        // dedupes on load AND append, but a crash here costs the whole
        // app, so never hand LazyColumn a duplicate key even if a
        // poisoned file somehow slips through.
        // v1.23.33 (audit L-46, CI compile fix): keyed to items — the dedup
        // used to re-run on EVERY recomposition of this list. Computed in
        // composable scope (the LazyColumn block itself is a LazyListScope,
        // not composable — remember() cannot live inside it).
        val unique = remember(items) { items.distinctBy { it.signalId } }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(unique, key = { it.signalId }) { signal -> SignalItem(signal) }
        }
    }
}

@Composable
private fun SignalItem(signal: Signal) {
    val accent = when (signal.type.name) {
        "alarm" -> Error
        "both" -> Amber
        else -> Info
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = DarkCard),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(signal.title.ifBlank { "(no title)" }, color = Amber, fontWeight = FontWeight.SemiBold)
                Text(signal.typeLabel, color = accent, fontWeight = FontWeight.SemiBold)
            }
            if (signal.message.isNotBlank()) {
                Text(signal.message, color = MaterialTheme.colorScheme.onSurface)
            }
            Text(
                "${Extensions.fullDateTime(signal.receivedAt)} · sender: ${signal.sender ?: "—"}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
