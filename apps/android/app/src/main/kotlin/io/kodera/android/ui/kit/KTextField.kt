package io.kodera.android.ui.kit

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import io.kodera.android.ui.theme.LocalKoderaPalette
import io.kodera.android.ui.theme.NativeTypography
import io.kodera.tokens.KoderaTokens

@Composable
internal fun KTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String? = null,
    errorMessage: String? = null,
    clearContentDescription: String? = null,
    onClear: (() -> Unit)? = null,
    enabled: Boolean = true,
    singleLine: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    contentDescription: String? = null,
) {
    val palette = LocalKoderaPalette.current
    val typography = NativeTypography.mobile
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(KoderaTokens.Radius.md)
    val effectiveLabel = contentDescription?.takeIf { it.isNotBlank() } ?: label?.takeIf { it.isNotBlank() }
    val errorText = errorMessage?.takeIf { it.isNotBlank() }
    val isError = errorText != null
    val selectionColors = TextSelectionColors(handleColor = palette.action, backgroundColor = palette.accentSoft)
    val colors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = palette.ink,
        unfocusedTextColor = palette.ink,
        errorTextColor = palette.ink,
        disabledTextColor = palette.onDisabled,
        focusedContainerColor = palette.sunken,
        unfocusedContainerColor = palette.sunken,
        errorContainerColor = palette.sunken,
        disabledContainerColor = palette.disabled,
        focusedPlaceholderColor = palette.placeholder,
        unfocusedPlaceholderColor = palette.placeholder,
        errorPlaceholderColor = palette.placeholder,
        disabledPlaceholderColor = palette.onDisabled,
        focusedBorderColor = palette.action,
        unfocusedBorderColor = palette.borderInput,
        errorBorderColor = palette.bad,
        disabledBorderColor = palette.borderSoft,
        errorSupportingTextColor = palette.badInk,
        disabledSupportingTextColor = palette.onDisabled,
    )
    val trailingIcon: (@Composable () -> Unit)? =
        if (value.isNotEmpty() && enabled && onClear != null && !clearContentDescription.isNullOrBlank()) {
            { KIconButton(KIconName.Close, clearContentDescription, onClick = onClear, selected = null) }
        } else {
            null
        }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(KoderaTokens.Space.s1)) {
        label?.let {
            Text(
                text = it,
                modifier = Modifier.clearAndSetSemantics {},
                color = if (enabled) palette.ink2 else palette.onDisabled,
                style = typography.footnote,
            )
        }
        CompositionLocalProvider(LocalTextSelectionColors provides selectionColors) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                modifier = Modifier.fillMaxWidth().heightIn(min = KoderaTokens.Mobile.HitTarget.minimum)
                    .semantics {
                        effectiveLabel?.let { this.contentDescription = it }
                        errorText?.let { error(it) }
                    },
                enabled = enabled,
                singleLine = singleLine,
                textStyle = typography.bodyCompact.copy(color = if (enabled) palette.ink else palette.onDisabled),
                keyboardOptions = keyboardOptions,
                keyboardActions = keyboardActions,
                visualTransformation = visualTransformation,
                interactionSource = interactionSource,
                cursorBrush = SolidColor(if (isError) palette.bad else palette.action),
                decorationBox = { innerTextField ->
                    OutlinedTextFieldDefaults.DecorationBox(
                        value = value,
                        innerTextField = innerTextField,
                        enabled = enabled,
                        singleLine = singleLine,
                        visualTransformation = visualTransformation,
                        interactionSource = interactionSource,
                        isError = isError,
                        placeholder = placeholder?.let { { Text(it, style = typography.bodyCompact) } },
                        trailingIcon = trailingIcon,
                        supportingText = errorText?.let {
                            {
                                Text(
                                    text = it,
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                    style = typography.footnote,
                                )
                            }
                        },
                        colors = colors,
                        contentPadding = PaddingValues(
                            horizontal = KoderaTokens.Space.s4,
                            vertical = KoderaTokens.Space.s3,
                        ),
                        container = {
                            OutlinedTextFieldDefaults.Container(
                                enabled = enabled,
                                isError = isError,
                                interactionSource = interactionSource,
                                colors = colors,
                                shape = shape,
                                focusedBorderThickness = 2.dp,
                                unfocusedBorderThickness = if (isError && enabled) 2.dp else KoderaTokens.Mobile.Border.hairline,
                            )
                        },
                    )
                },
            )
        }
    }
}
