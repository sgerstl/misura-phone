package com.misura.phone.cards

import android.content.Context
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import java.io.File

/** How Misura looks (design-system §13). Same layout, motion and states in every look; only type, colour and texture differ. */
enum class Look(val label: String) { MISURA("Misura"), NOTHING("Nothing") }

object Looks {
    private const val PREFS = "look"
    private const val KEY = "look"

    /** Read by every token. Set at app start and when the owner picks another look; open screens then recreate. */
    @Volatile var current: Look = Look.MISURA
        private set
    val nothing: Boolean get() = current == Look.NOTHING

    // Nothing OS's own faces are read from the phone at runtime and never shipped: there is no licence to redistribute them.
    internal var fontDir = File("/system/fonts")
    private val nothingFiles = listOf("NDot55Caps.otf", "Ndot-57.otf", "NType82-Headline.otf", "NType82-Regular.otf")

    /** The Nothing look is offered only where Nothing OS's fonts are on the phone. */
    fun available(): List<Look> = if (nothingFiles.all { File(fontDir, it).canRead() }) Look.entries else listOf(Look.MISURA)

    /** The saved look if it is still available; otherwise Nothing where it is available (a Nothing phone), else Misura. */
    internal fun pick(saved: String?): Look {
        val open = available()
        Look.entries.firstOrNull { it.name == saved }?.takeIf { it in open }?.let { return it }
        return if (Look.NOTHING in open) Look.NOTHING else Look.MISURA
    }

    fun load(context: Context) { current = pick(prefs(context).getString(KEY, null)) }

    fun save(context: Context, look: Look) {
        prefs(context).edit().putString(KEY, look.name).apply()
        current = pick(look.name)
    }

    internal fun use(look: Look) { current = look }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun system(name: String) = FontFamily(Font(File(fontDir, name)))
    // Small dot labels are always capitals in Nothing OS; its caps cut draws lowercase as capitals.
    val ndot55: FontFamily by lazy { system("NDot55Caps.otf") }
    val ndot57: FontFamily by lazy { system("Ndot-57.otf") }
    val ntypeHeadline: FontFamily by lazy { system("NType82-Headline.otf") }
    val ntype: FontFamily by lazy { system("NType82-Regular.otf") }
}
