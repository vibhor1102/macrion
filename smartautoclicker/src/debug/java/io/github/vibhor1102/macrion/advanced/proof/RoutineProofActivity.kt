/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.proof

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme

/** Temporary internal controls for the runtime proof; not the Advanced editor. */
class RoutineProofActivity : ComponentActivity() {
    private val viewModel: PythonWorkerProofViewModel by viewModels()

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val controller = viewModel.controller
            val state by controller.state.collectAsStateWithLifecycle()
            MacrionTheme {
                Scaffold(topBar = {
                    TopAppBar(
                        title = { Text(stringResource(R.string.routine_proof_title)) },
                        navigationIcon = {
                            IconButton(onClick = ::finish) {
                                Icon(painterResource(R.drawable.ic_back), stringResource(R.string.content_desc_back))
                            }
                        },
                    )
                }) { padding ->
                    LazyColumn(
                        modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        item { Text(stringResource(R.string.routine_proof_description)) }
                        item { Text(stringResource(state.status.routineLabel()), style = MaterialTheme.typography.titleMedium) }
                        for ((program, title, description) in samples) {
                            item(key = program) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Button(
                                        onClick = { controller.run(program) },
                                        enabled = !state.isActive,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text(stringResource(title)) }
                                    Text(stringResource(description), style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                        item {
                            Button(
                                onClick = controller::stop,
                                enabled = state.isActive,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.python_worker_proof_stop)) }
                        }
                        item { Text(stringResource(R.string.python_worker_proof_events), style = MaterialTheme.typography.titleSmall) }
                        item {
                            SelectionContainer {
                                Text(state.events.joinToString("\n"), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }

    private companion object {
        val samples = listOf(
            Triple(PythonWorkerProofProtocol.PROGRAM_BATTLE_RECOVERY, R.string.routine_proof_recovery, R.string.routine_proof_recovery_description),
            Triple(PythonWorkerProofProtocol.PROGRAM_GROUP_WAIT, R.string.routine_proof_wait, R.string.routine_proof_wait_description),
            Triple(PythonWorkerProofProtocol.PROGRAM_GROUP_CONCURRENT, R.string.routine_proof_concurrent, R.string.routine_proof_concurrent_description),
            Triple(PythonWorkerProofProtocol.PROGRAM_STALE_ACTIVATION, R.string.routine_proof_stale, R.string.routine_proof_stale_description),
        )
    }
}

private fun PythonWorkerProofStatus.routineLabel(): Int = when (this) {
    PythonWorkerProofStatus.IDLE -> R.string.python_worker_proof_idle
    PythonWorkerProofStatus.STARTING -> R.string.python_worker_proof_starting
    PythonWorkerProofStatus.RUNNING -> R.string.python_worker_proof_running
    PythonWorkerProofStatus.STOPPING -> R.string.python_worker_proof_stopping
    PythonWorkerProofStatus.COMPLETED -> R.string.python_worker_proof_completed
    PythonWorkerProofStatus.STOPPED -> R.string.python_worker_proof_stopped
    PythonWorkerProofStatus.ERROR -> R.string.python_worker_proof_failed
}
