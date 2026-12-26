package com.weekd.miracastreceiver.miracast

/** Shared result contract only; Channel 1 and Channel 2 keep separate execution paths. */
enum class WfdAdvertiseResult {
    COMMAND_SENT,
    ROOT_UNAVAILABLE,
    HELPER_MISSING,
    SOCKET_UNAVAILABLE,
    COMMAND_FAILED
}
