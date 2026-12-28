package com.weekd.miracastreceiver.miracast

/** Read-only UIBC sender surface consumed by the shared player UI. */
interface MiracastUibcSender {
    val connected: Boolean
    fun takeStats(): IntArray
}
