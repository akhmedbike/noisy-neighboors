package com.nightwatch.noise.util

import java.util.Locale

fun interfaceText(english: String, russian: String): String =
    if (Locale.getDefault().language == "ru") russian else english
