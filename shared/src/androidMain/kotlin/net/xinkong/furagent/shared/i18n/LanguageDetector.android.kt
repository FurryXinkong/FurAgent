package net.xinkong.furagent.shared.i18n

import java.util.*

actual fun detectSystemLanguageTag(): String = Locale.getDefault().toString()
