package com.ideasdeveloper.bms.server.translation

/** Why the translator of a company can or cannot translate right now (TRADUCTOR_SERVIDOR_DISENO.md §2). */
enum class TranslatorStatus {
    /** A key (the company's own or the server's) is set and nothing stops it. */
    Ready,

    /** No key: neither the company has its own nor the server has one. */
    NotConfigured,

    /** The provider failed lately: it is not called again for a few minutes. */
    Paused,

    /** The company spent its monthly quota (or, with a key of its own, its daily safety limit). */
    CompanyCapReached,

    /** The server spent its monthly budget (what it pays for every company). */
    ServerCapReached,

    /** A key is stored but cannot be opened (the master key is missing or changed). */
    KeyUnreadable,
}
