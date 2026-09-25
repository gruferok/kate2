package com.katplus.app.ui.music.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.katplus.app.ui.music.MusicViewModel
import com.katplus.app.ui.music.sharedMusicViewModel
import com.katplus.app.ui.theme.Blush
import com.katplus.app.ui.theme.Border
import com.katplus.app.ui.theme.Gray
import com.katplus.app.ui.theme.Layer
import com.katplus.app.ui.theme.White

/**
 * A search field that remembers what was typed into it and offers those terms
 * back, ranked by how often each was used.
 *
 * [scope] picks which history this field reads and writes — see
 * [com.katplus.app.data.local.dao.SearchScope]. Suggestions appear only while
 * the field has focus, so a committed search isn't covered by a dropdown the
 * user has to dismiss before seeing results.
 *
 * A term is recorded when the search is COMMITTED — keyboard action, suggestion
 * tap, or the field losing focus with text still in it — never per keystroke.
 * Recording every keystroke would fill the history with the prefix of every
 * word ever typed ("m", "me", "met", …) and make the frequency ranking
 * meaningless.
 */
@Composable
fun SearchFieldWithSuggestions(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    scope: String,
    modifier: Modifier = Modifier,
    viewModel: MusicViewModel = sharedMusicViewModel(),
    /** Fired when the user commits a search (IME action or suggestion tap). */
    onSubmit: (String) -> Unit = {}
) {
    val focusManager = LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    var suggestions by remember { mutableStateOf<List<String>>(emptyList()) }
    // The last term we counted, so committing the same text twice (tap a
    // suggestion, then blur) doesn't inflate its use count.
    var lastRecorded by remember { mutableStateOf("") }

    fun commit(term: String) {
        val trimmed = term.trim()
        if (trimmed.isBlank() || trimmed.equals(lastRecorded, ignoreCase = true)) return
        lastRecorded = trimmed
        viewModel.recordSearchTerm(scope, trimmed)
    }

    // Re-query on every keystroke: the lookup is a LIKE over at most 100 rows
    // in a table nothing else writes to, and Compose cancels the previous
    // effect before starting the next one.
    LaunchedEffect(scope, query, focused) {
        suggestions = if (focused) viewModel.searchSuggestions(scope, query) else emptyList()
    }

    Column(modifier = modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .onFocusChanged { state ->
                    // Losing focus with text in the field is a commit: the user
                    // typed something, looked at the results and moved on.
                    if (focused && !state.isFocused) commit(query)
                    focused = state.isFocused
                },
            placeholder = { Text(placeholder, color = Gray) },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = Gray) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onQueryChange("") }) {
                        Icon(Icons.Default.Close, contentDescription = "Очистить", tint = Gray)
                    }
                }
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(
                onSearch = {
                    commit(query)
                    onSubmit(query.trim())
                    focusManager.clearFocus()
                }
            ),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = White,
                unfocusedTextColor = White,
                cursorColor = Blush,
                focusedBorderColor = Blush,
                unfocusedBorderColor = Border,
                focusedContainerColor = Layer,
                unfocusedContainerColor = Layer
            )
        )
        // Plain Column, not a LazyColumn: the list is capped at six rows by the
        // DAO limit, and a lazy list nested in a scrolling parent would need an
        // explicit height it has no natural value for.
        if (focused && suggestions.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Layer)
            ) {
                for (term in suggestions) {
                    SuggestionRow(
                        term = term,
                        onPick = {
                            onQueryChange(term)
                            commit(term)
                            onSubmit(term)
                            focusManager.clearFocus()
                        },
                        onForget = {
                            viewModel.forgetSearchTerm(scope, term)
                            suggestions = suggestions.filterNot { it == term }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun SuggestionRow(
    term: String,
    onPick: () -> Unit,
    onForget: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onPick)
            .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Default.History,
            contentDescription = null,
            tint = Gray,
            modifier = Modifier.size(18.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = term,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Normal,
            color = White,
            maxLines = 1,
            modifier = Modifier.weight(1f)
        )
        IconButton(onClick = onForget, modifier = Modifier.size(32.dp)) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = "Забыть запрос",
                tint = Gray,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}
