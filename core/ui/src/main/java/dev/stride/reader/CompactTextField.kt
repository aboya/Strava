package dev.stride.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.stride.reader.ui.R

@Composable
fun CompactTextField(
    value: String, onValueChange: (String) -> Unit, label: String,
    modifier: Modifier = Modifier.fillMaxWidth(), placeholder: String = label,
    enabled: Boolean = true, isError: Boolean = false, minLines: Int = 1, maxLines: Int = 1,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    leading: (@Composable () -> Unit)? = null, trailing: (@Composable () -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyMedium
    val shape = RoundedCornerShape(18.dp)
    BasicTextField(
        value = value, onValueChange = onValueChange,
        modifier = modifier.semantics { contentDescription = label },
        enabled = enabled, singleLine = maxLines == 1, minLines = minLines, maxLines = maxLines,
        textStyle = style.copy(color = colors.onSurface.copy(alpha = if (enabled) 1f else .5f)),
        cursorBrush = SolidColor(Orange), visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions, keyboardActions = keyboardActions
    ) { input ->
        Box {
            Box(Modifier.matchParentSize().padding(vertical = 6.dp)
                .background(colors.onSurface.copy(alpha = 0.07f), shape)
                .then(if (isError) Modifier.border(1.dp, colors.error, shape) else Modifier))
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                leading?.invoke()
                Box(Modifier.weight(1f).padding(start = if (leading == null) 2.dp else 8.dp,
                    end = if (trailing == null) 14.dp else 8.dp, top = 12.dp, bottom = 12.dp)) {
                    if (value.isEmpty()) Text(placeholder, style = style, color = colors.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    input()
                }
                trailing?.invoke()
            }
        }
    }
}

@Composable
fun RoundedSearch(
    query: String, label: String, placeholder: String, focused: () -> Unit = {},
    modifier: Modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp), edit: (String) -> Unit
) {
    val focus = LocalFocusManager.current
    CompactTextField(query, edit, label, modifier.onFocusChanged { if (it.isFocused) focused() }, placeholder,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        leading = { Icon(Icons.Default.Search, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) },
        trailing = {
            if (query.isNotEmpty()) IconButton(onClick = { edit("") }) {
                Icon(Icons.Default.Close, stringResource(R.string.ui_clear), Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        })
}
