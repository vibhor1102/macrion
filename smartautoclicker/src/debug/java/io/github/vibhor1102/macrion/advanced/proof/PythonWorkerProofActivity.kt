/*
 * Copyright (C) 2026 Vibhor Goel
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package io.github.vibhor1102.macrion.advanced.proof

import android.app.Application
import android.os.Bundle
import android.os.Process
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.annotation.Keep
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
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.vibhor1102.macrion.R
import io.github.vibhor1102.macrion.core.ui.compose.MacrionTheme

/** Internal lifecycle proof, deliberately separate from macro authoring. */
class PythonWorkerProofActivity : ComponentActivity() {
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
                        title = { Text(stringResource(R.string.python_worker_proof_title)) },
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
                        item { Text(stringResource(R.string.python_worker_proof_description)) }
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(stringResource(state.status.label()), style = MaterialTheme.typography.titleMedium)
                                Text(stringResource(R.string.python_worker_proof_host_pid, Process.myPid()))
                                state.workerPid?.let { Text(stringResource(R.string.python_worker_proof_worker_pid, it)) }
                            }
                        }
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { controller.run(PythonWorkerProofProtocol.PROGRAM_COMPLETED) },
                                    enabled = !state.isActive,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.python_worker_proof_normal)) }
                                Button(
                                    onClick = { controller.run(PythonWorkerProofProtocol.PROGRAM_STUCK) },
                                    enabled = !state.isActive,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.python_worker_proof_stuck)) }
                                Button(
                                    onClick = { controller.run(PythonWorkerProofProtocol.PROGRAM_ERROR) },
                                    enabled = !state.isActive,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.python_worker_proof_error)) }
                                Button(
                                    onClick = controller::stop,
                                    enabled = state.isActive,
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(stringResource(R.string.python_worker_proof_stop)) }
                            }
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
}

// AndroidViewModelFactory invokes this constructor reflectively in minified local builds.
@Keep
internal class PythonWorkerProofViewModel(application: Application) : AndroidViewModel(application) {
    val controller = PythonWorkerProofController(application)

    override fun onCleared() {
        controller.close()
    }
}

private fun PythonWorkerProofStatus.label(): Int = when (this) {
    PythonWorkerProofStatus.IDLE -> R.string.python_worker_proof_idle
    PythonWorkerProofStatus.STARTING -> R.string.python_worker_proof_starting
    PythonWorkerProofStatus.RUNNING -> R.string.python_worker_proof_running
    PythonWorkerProofStatus.STOPPING -> R.string.python_worker_proof_stopping
    PythonWorkerProofStatus.COMPLETED -> R.string.python_worker_proof_completed
    PythonWorkerProofStatus.STOPPED -> R.string.python_worker_proof_stopped
    PythonWorkerProofStatus.ERROR -> R.string.python_worker_proof_failed
}
