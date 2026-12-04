package com.nuvio.app.controller

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * In-app, controller-driven on-screen keyboard.
 *
 * Why it exists: the OS keyboard integration ([PlatformVirtualKeyboard]) only works on Windows
 * (TabTip / osk). On Linux / SteamOS there is nothing to open, so text fields cannot be filled
 * with a gamepad.
 *
 * Conflict-free design:
 *  - While [isOpen] is true, [ControllerManager.dispatchEvent] hands every controller event to
 *    [handleEvent] and returns. [ControllerFocusEngine] and every other observer never see them,
 *    so D-Pad / A / B cannot move focus or trigger actions behind the keyboard.
 *  - The keyboard registers NO focus nodes. It owns its own selection state.
 *  - It is bound to a text field through lambdas ([open]), so it holds no reference to any screen.
 *  - It is only drawn / active when [isSupported] is true (set by the desktop entry point).
 */
object OnScreenKeyboard {

    /** Set at startup by the platform entry point. Stays false on Android / iOS / Windows-native. */
    @Volatile
    var isSupported: Boolean = false

    private val _isOpen = MutableStateFlow(false)
    val isOpen: StateFlow<Boolean> = _isOpen.asStateFlow()

    internal data class UiState(
        val layer: OskLayer = OskLayer.Letters,
        val shift: Boolean = false,
        val row: Int = 1,
        val col: Int = 0,
    )

    private val _ui = MutableStateFlow(UiState())
    internal val ui: StateFlow<UiState> = _ui.asStateFlow()

    private var getText: () -> String = { "" }
    private var setText: (String) -> Unit = {}
    private var onSubmit: (() -> Unit)? = null
    private var onClosed: (() -> Unit)? = null

    /**
     * Opens the keyboard bound to a text field.
     * @return true if opened; false when unsupported on this platform.
     */
    fun open(
        getText: () -> String,
        setText: (String) -> Unit,
        onSubmit: (() -> Unit)? = null,
        onClosed: (() -> Unit)? = null,
    ): Boolean {
        if (!isSupported) return false
        this.getText = getText
        this.setText = setText
        this.onSubmit = onSubmit
        this.onClosed = onClosed
        _ui.value = UiState()
        _isOpen.value = true
        return true
    }

    fun close() {
        if (!_isOpen.value) return
        _isOpen.value = false
        val callback = onClosed
        getText = { "" }
        setText = {}
        onSubmit = null
        onClosed = null
        callback?.invoke()
    }

    /** Returns true when the event was consumed (always, while the keyboard is open). */
    internal fun handleEvent(event: ControllerEvent): Boolean {
        if (!_isOpen.value) return false
        when (event) {
            is ControllerEvent.Navigate -> move(event.direction)
            is ControllerEvent.ButtonPressed -> when (event.button) {
                XboxButton.A -> pressSelected()
                XboxButton.B -> close()
                XboxButton.X -> backspace()
                XboxButton.Y -> append(" ")
                XboxButton.LB, XboxButton.LT -> toggleShift()
                XboxButton.Menu -> submit()
                else -> Unit
            }
            is ControllerEvent.ButtonReleased -> Unit
            is ControllerEvent.AnalogScroll -> Unit
        }
        return true
    }

    /** Used by touch / mouse taps on a key. */
    internal fun pressAt(row: Int, col: Int) {
        val rows = layoutFor(_ui.value.layer)
        val key = rows.getOrNull(row)?.getOrNull(col)?.key ?: return
        _ui.value = _ui.value.copy(row = row, col = col)
        press(key)
    }

    private fun pressSelected() {
        val s = _ui.value
        val key = layoutFor(s.layer).getOrNull(s.row)?.getOrNull(s.col)?.key ?: return
        press(key)
    }

    private fun press(key: OskKey) {
        when (key) {
            is OskKey.Glyph -> {
                val s = _ui.value
                append(if (s.shift) key.value.uppercase() else key.value)
                if (s.shift) _ui.value = _ui.value.copy(shift = false)
            }
            OskKey.Shift -> toggleShift()
            OskKey.Backspace -> backspace()
            OskKey.Space -> append(" ")
            OskKey.Submit -> submit()
            is OskKey.SwitchLayer -> switchLayer(key.target)
        }
    }

    private fun append(text: String) {
        setText(getText() + text)
    }

    private fun backspace() {
        val current = getText()
        if (current.isNotEmpty()) setText(current.dropLast(1))
    }

    private fun toggleShift() {
        _ui.value = _ui.value.copy(shift = !_ui.value.shift)
    }

    private fun submit() {
        val callback = onSubmit
        close()
        callback?.invoke()
    }

    private fun switchLayer(target: OskLayer) {
        val s = _ui.value
        val oldRows = layoutFor(s.layer)
        val newRows = layoutFor(target)
        val newRow = s.row.coerceIn(0, newRows.lastIndex)
        val x = centerX(oldRows.getOrNull(s.row) ?: oldRows.first(), s.col)
        _ui.value = s.copy(layer = target, row = newRow, col = colForX(newRows[newRow], x))
    }

    private fun move(direction: ControllerDirection) {
        val s = _ui.value
        val rows = layoutFor(s.layer)
        val currentRow = rows[s.row.coerceIn(0, rows.lastIndex)]
        when (direction) {
            ControllerDirection.Left -> {
                val col = if (s.col <= 0) currentRow.lastIndex else s.col - 1
                _ui.value = s.copy(col = col)
            }
            ControllerDirection.Right -> {
                val col = if (s.col >= currentRow.lastIndex) 0 else s.col + 1
                _ui.value = s.copy(col = col)
            }
            ControllerDirection.Up, ControllerDirection.Down -> {
                val delta = if (direction == ControllerDirection.Up) -1 else 1
                val newRow = (s.row + delta).coerceIn(0, rows.lastIndex)
                if (newRow != s.row) {
                    val x = centerX(currentRow, s.col)
                    _ui.value = s.copy(row = newRow, col = colForX(rows[newRow], x))
                }
            }
        }
    }

    // --- Layout ---------------------------------------------------------------------------

    internal enum class OskLayer { Letters, Accents }

    internal sealed interface OskKey {
        data class Glyph(val value: String) : OskKey
        data object Shift : OskKey
        data object Backspace : OskKey
        data object Space : OskKey
        data object Submit : OskKey
        data class SwitchLayer(val target: OskLayer) : OskKey
    }

    internal data class OskCell(val key: OskKey, val weight: Float = 1f)

    private fun glyphs(chars: String): List<OskCell> =
        chars.map { OskCell(OskKey.Glyph(it.toString())) }

    private val lettersLayout: List<List<OskCell>> = listOf(
        glyphs("1234567890"),
        glyphs("qwertyuiop"),
        glyphs("asdfghjkl'"),
        listOf(OskCell(OskKey.Shift, 1.6f)) + glyphs("zxcvbnm") + OskCell(OskKey.Backspace, 1.6f),
        listOf(
            OskCell(OskKey.SwitchLayer(OskLayer.Accents), 1.8f),
            OskCell(OskKey.Space, 5.2f),
            OskCell(OskKey.Submit, 1.8f),
        ),
    )

    private val accentsLayout: List<List<OskCell>> = listOf(
        glyphs("áàâãäéèêëí"),
        glyphs("îïóòôõöúùû"),
        glyphs("üçñ.,-:;!?"),
        listOf(OskCell(OskKey.Shift, 1.6f)) + glyphs("&+()/_\"") + OskCell(OskKey.Backspace, 1.6f),
        listOf(
            OskCell(OskKey.SwitchLayer(OskLayer.Letters), 1.8f),
            OskCell(OskKey.Space, 5.2f),
            OskCell(OskKey.Submit, 1.8f),
        ),
    )

    internal fun layoutFor(layer: OskLayer): List<List<OskCell>> = when (layer) {
        OskLayer.Letters -> lettersLayout
        OskLayer.Accents -> accentsLayout
    }

    /** Horizontal centre of a key as a 0..1 fraction of the row width (used for Up/Down moves). */
    private fun centerX(row: List<OskCell>, col: Int): Float {
        val total = row.sumOf { it.weight.toDouble() }.toFloat()
        if (total <= 0f) return 0f
        val index = col.coerceIn(0, row.lastIndex)
        val before = row.take(index).sumOf { it.weight.toDouble() }.toFloat()
        return (before + row[index].weight / 2f) / total
    }

    private fun colForX(row: List<OskCell>, x: Float): Int {
        val total = row.sumOf { it.weight.toDouble() }.toFloat()
        var acc = 0f
        row.forEachIndexed { index, cell ->
            acc += cell.weight
            if (x <= acc / total) return index
        }
        return row.lastIndex
    }
}

private val KeyboardBackground = Color(0xF2101114)

@Composable
private fun keyLabel(key: OnScreenKeyboard.OskKey, shift: Boolean): String = when (key) {
    is OnScreenKeyboard.OskKey.Glyph -> if (shift) key.value.uppercase() else key.value
    OnScreenKeyboard.OskKey.Shift -> "Shift"
    OnScreenKeyboard.OskKey.Backspace -> "Delete"
    OnScreenKeyboard.OskKey.Space -> "Space"
    OnScreenKeyboard.OskKey.Submit -> "Search"
    is OnScreenKeyboard.OskKey.SwitchLayer ->
        if (key.target == OnScreenKeyboard.OskLayer.Accents) "\u00E1\u00E7 .," else "ABC"
}

/**
 * Draws the keyboard at the bottom of the window while it is open. Mount once, inside the
 * app-wide overlay Box (see [ControllerMainOverlay]).
 */
@Composable
fun BoxScope.OnScreenKeyboardOverlay() {
    val open by OnScreenKeyboard.isOpen.collectAsState()
    if (!open) return
    val ui by OnScreenKeyboard.ui.collectAsState()
    val rows = OnScreenKeyboard.layoutFor(ui.layer)
    val shape = RoundedCornerShape(10.dp)

    Column(
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .fillMaxWidth()
            .zIndex(200f)
            .background(KeyboardBackground)
            // Swallow taps so nothing underneath the keyboard is clicked by accident.
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(horizontal = 24.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        rows.forEachIndexed { rowIndex, rowCells ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                rowCells.forEachIndexed { colIndex, cell ->
                    val selected = rowIndex == ui.row && colIndex == ui.col
                    val isShiftActive = cell.key == OnScreenKeyboard.OskKey.Shift && ui.shift
                    val background = when {
                        selected -> Color.White
                        isShiftActive -> MaterialTheme.colorScheme.primary
                        else -> Color.White.copy(alpha = 0.10f)
                    }
                    val contentColor = when {
                        selected -> Color.Black
                        isShiftActive -> MaterialTheme.colorScheme.onPrimary
                        else -> Color.White
                    }
                    Box(
                        modifier = Modifier
                            .weight(cell.weight)
                            .height(46.dp)
                            .clip(shape)
                            .background(background)
                            .then(
                                if (selected) Modifier else Modifier.border(1.dp, Color.White.copy(alpha = 0.08f), shape),
                            )
                            .pointerInput(rowIndex, colIndex, ui.layer) {
                                detectTapGestures { OnScreenKeyboard.pressAt(rowIndex, colIndex) }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = keyLabel(cell.key, ui.shift),
                            color = contentColor,
                            fontSize = if (cell.key is OnScreenKeyboard.OskKey.Glyph) 20.sp else 15.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        Text(
            text = "A Type    X Delete    Y Space    LB Shift    Menu Search    B Close",
            color = Color.White.copy(alpha = 0.6f),
            fontSize = 13.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
        )
    }
}
