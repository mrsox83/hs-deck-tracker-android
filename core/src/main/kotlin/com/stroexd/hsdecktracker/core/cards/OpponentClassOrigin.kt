package com.stroexd.hsdecktracker.core.cards

import kotlinx.serialization.Serializable

/** Absent in legacy JSON: do not invent the origin of an existing saved class. */
@Serializable
enum class OpponentClassOrigin { LEGACY_UNSPECIFIED, AUTOMATIC, MANUAL }
