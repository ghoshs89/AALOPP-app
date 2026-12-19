package com.puzzlequest.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.puzzlequest.app.sync.AuthState
import com.puzzlequest.app.sync.SyncPhase
import com.puzzlequest.app.sync.SyncRepository
import com.puzzlequest.app.ui.theme.QuestColors
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable
fun CloudSyncCard(syncRepository: SyncRepository) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by syncRepository.status.collectAsStateWithLifecycle()
    val authState by syncRepository.authManager.authState.collectAsStateWithLifecycle()
    val fmt = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }

    val badgeText: String
    val badgeBg: androidx.compose.ui.graphics.Color
    val badgeFg: androidx.compose.ui.graphics.Color
    when {
        !status.isSignedIn -> {
            badgeText = "Not signed in"
            badgeBg = QuestColors.BgDeep
            badgeFg = QuestColors.CreamDim
        }
        status.phase == SyncPhase.SYNCING -> {
            badgeText = "Syncing..."
            badgeBg = QuestColors.Gold.copy(alpha = 0.2f)
            badgeFg = QuestColors.Gold
        }
        status.phase == SyncPhase.ERROR -> {
            badgeText = "Attention"
            badgeBg = QuestColors.Danger.copy(alpha = 0.2f)
            badgeFg = QuestColors.Danger
        }
        status.pendingCount > 0 -> {
            badgeText = "${status.pendingCount} pending"
            badgeBg = QuestColors.Gold.copy(alpha = 0.2f)
            badgeFg = QuestColors.Gold
        }
        else -> {
            badgeText = "Synced"
            badgeBg = QuestColors.Moss.copy(alpha = 0.22f)
            badgeFg = QuestColors.MossLight
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(QuestColors.BgMid)
            .border(1.dp, QuestColors.Gold.copy(alpha = 0.28f), RoundedCornerShape(20.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Cloud sync",
                color = QuestColors.Cream,
                fontWeight = FontWeight.ExtraBold,
                fontSize = 18.sp,
            )
            Text(
                text = badgeText,
                color = badgeFg,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(badgeBg)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }

        if (!status.isSignedIn) {
            Text(
                text = "Sign in once with the family Google account to sync Aishik's answers, daily challenges, and notes two-way with aalopp.vercel.app.",
                color = QuestColors.CreamDim,
                fontSize = 14.sp,
            )
            if (authState is AuthState.Error) {
                Text(
                    text = (authState as AuthState.Error).message,
                    color = QuestColors.Danger,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Button(
                onClick = { syncRepository.authManager.startGoogleSignIn(context) },
                enabled = authState !is AuthState.SigningIn,
                colors = ButtonDefaults.buttonColors(
                    containerColor = QuestColors.Gold,
                    contentColor = QuestColors.Ink,
                ),
            ) {
                Text(
                    text = if (authState is AuthState.SigningIn) "Opening Google sign-in..." else "Sign in with Google",
                    fontWeight = FontWeight.Bold,
                )
            }
        } else {
            val email = status.userEmail ?: "Family account"
            Text(
                text = "Account: $email",
                color = QuestColors.Cream,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )
            val syncTimeLabel = when {
                status.phase == SyncPhase.SYNCING -> "Syncing with aalopp.vercel.app..."
                status.lastSyncedAtMs != null -> status.lastSyncedAtMs?.let { "Last synced: ${fmt.format(Date(it))}" } ?: ""
                else -> "Waiting for initial sync"
            }
            Text(
                text = "$syncTimeLabel · Pending uploads: ${status.pendingCount}",
                color = QuestColors.CreamDim,
                fontSize = 13.sp,
            )
            status.lastError?.takeIf { it.isNotBlank() }?.let { err ->
                Text(
                    text = err,
                    color = QuestColors.Danger,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = { scope.launch { syncRepository.syncNow("manual") } },
                    enabled = status.phase != SyncPhase.SYNCING,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = QuestColors.Moss,
                        contentColor = QuestColors.Ink,
                    ),
                ) {
                    Text(
                        text = if (status.phase == SyncPhase.SYNCING) "Syncing..." else "Sync now",
                        fontWeight = FontWeight.Bold,
                    )
                }
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            syncRepository.authManager.signOut()
                            syncRepository.refreshSnapshot()
                        }
                    },
                    enabled = status.phase != SyncPhase.SYNCING,
                ) {
                    Text("Sign out", color = QuestColors.Danger)
                }
            }
        }
    }
}
