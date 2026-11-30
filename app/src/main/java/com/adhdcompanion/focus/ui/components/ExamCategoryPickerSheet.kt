package com.adhdcompanion.focus.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.LockClock
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.adhdcompanion.focus.data.prefs.SecurePrefsManager
import com.adhdcompanion.focus.model.ExamCategoryCatalog
import com.adhdcompanion.focus.model.ExamCategoryOption
import com.adhdcompanion.focus.ui.theme.AmoledBlack
import com.adhdcompanion.focus.ui.theme.AmoledOutline
import com.adhdcompanion.focus.ui.theme.AmoledOutlineSubtle
import com.adhdcompanion.focus.ui.theme.AmoledSurface
import com.adhdcompanion.focus.ui.theme.AmoledSurfaceElevated
import com.adhdcompanion.focus.ui.theme.FocusAmber
import com.adhdcompanion.focus.ui.theme.FocusEmerald
import com.adhdcompanion.focus.ui.theme.FocusEmeraldDim
import com.adhdcompanion.focus.ui.theme.OnAmoled
import com.adhdcompanion.focus.ui.theme.OnAmoledMuted
import com.adhdcompanion.focus.ui.theme.OnAmoledSubtle

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ExamCategoryPickerSheet(
    prefs: SecurePrefsManager,
    selectedCategoryId: String? = prefs.studyCategoryId,
    allowImmediateChangeDuringOnboarding: Boolean = false,
    onDismiss: () -> Unit,
    onCategorySelected: (ExamCategoryOption) -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    val cooldownHours = remember(prefs.studyCategoryUpdatedAtMillis, allowImmediateChangeDuringOnboarding) {
        if (allowImmediateChangeDuringOnboarding) 0
        else ExamCategoryCatalog.remainingCooldownHours(prefs.studyCategoryUpdatedAtMillis)
    }
    val isLocked = cooldownHours > 0

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = AmoledSurfaceElevated,
        contentColor = OnAmoled
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 26.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "Category",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = OnAmoled
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = if (isLocked) {
                            "Category locked · $cooldownHours h remaining before next change"
                        } else {
                            "Choose your exam track · You can't change it again for 24 hours"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isLocked) FocusAmber else OnAmoledMuted
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Filled.Close, contentDescription = "Close category picker", tint = OnAmoledMuted)
                }
            }

            if (isLocked) {
                Spacer(Modifier.height(10.dp))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = FocusAmber.copy(alpha = 0.12f),
                    border = BorderStroke(0.75.dp, FocusAmber.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Filled.LockClock,
                            contentDescription = null,
                            tint = FocusAmber,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "24-hour study category lock active (${cooldownHours}h left) to keep Study Hall rankings fair.",
                            style = MaterialTheme.typography.bodySmall,
                            color = OnAmoled
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                leadingIcon = {
                    Icon(Icons.Filled.Search, contentDescription = null, tint = OnAmoledMuted)
                },
                placeholder = { Text("Search JEE, NEET, UPSC, School, Coding...") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("exam_category_search_input")
            )

            Spacer(Modifier.height(14.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                val query = searchQuery.trim().lowercase()
                ExamCategoryCatalog.groups.forEach { group ->
                    val filtered = if (query.isBlank()) {
                        group.options
                    } else {
                        group.options.filter {
                            it.label.lowercase().contains(query) ||
                                it.shortLabel.lowercase().contains(query) ||
                                group.title.lowercase().contains(query)
                        }
                    }

                    if (filtered.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = group.title,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = OnAmoledMuted
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                filtered.forEach { option ->
                                    val isSelected = option.id == selectedCategoryId
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = when {
                                            isSelected -> FocusEmeraldDim
                                            else -> AmoledSurface
                                        },
                                        border = BorderStroke(
                                            width = if (isSelected) 1.25.dp else 0.75.dp,
                                            color = if (isSelected) FocusEmerald else AmoledOutlineSubtle
                                        ),
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(12.dp))
                                            .clickable(enabled = !isLocked || isSelected) {
                                                if (!isLocked) {
                                                    prefs.studyCategoryId = option.id
                                                    prefs.studyCategoryLabel = option.shortLabel
                                                    prefs.studyCategoryUpdatedAtMillis = System.currentTimeMillis()
                                                    prefs.onboardingExamDream = option.shortLabel
                                                    onCategorySelected(option)
                                                    onDismiss()
                                                }
                                            }
                                            .testTag("category_option_${option.id}")
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            if (isSelected) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(16.dp)
                                                        .clip(CircleShape)
                                                        .background(FocusEmerald),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Icon(
                                                        Icons.Filled.Check,
                                                        contentDescription = null,
                                                        tint = AmoledBlack,
                                                        modifier = Modifier.size(11.dp)
                                                    )
                                                }
                                                Spacer(Modifier.width(6.dp))
                                            }
                                            Text(
                                                text = option.label,
                                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
                                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                                color = when {
                                                    isSelected -> FocusEmerald
                                                    isLocked -> OnAmoledSubtle
                                                    else -> OnAmoled
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
