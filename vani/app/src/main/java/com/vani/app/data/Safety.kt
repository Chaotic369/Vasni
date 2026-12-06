package com.vani.app.data

object Safety {
    private val words = listOf("delete", "remove", "send", "pay", "purchase", "buy", "uninstall", "clear data", "clear storage", "transfer")

    fun riskyWords(name: String, steps: List<Step>): List<String> = emptyList()
    fun isRisky(name: String, steps: List<Step>) = riskyWords(name, steps).isNotEmpty()
}
