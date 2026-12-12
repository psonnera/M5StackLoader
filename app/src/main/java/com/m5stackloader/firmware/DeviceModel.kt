/*
 * M5StackLoader - flash M5_NightscoutMon onto an M5Stack from Android.
 * Copyright (C) 2026 Patrick Sonnerat <psonnera>
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later version.
 */
package com.m5stackloader.firmware

import com.m5stackloader.esp.Chip
import com.m5stackloader.esp.FlashSizes

/**
 * Turns what the chip told us about itself into the firmware variants it can run.
 *
 * The M5Stack builds map cleanly onto (chip, flash size), so an M5Stack owner never has
 * to pick a model:
 *   ESP32-S3            -> CoreS3
 *   ESP32 with 4MB      -> Basic_4MB   (old Basic, <= 2020.5, no PSRAM)
 *   ESP32 with >= 16MB  -> ESP32_16MB  (Basic 16MB/v2.7, Fire, all Core2)
 *
 * The firmware repositories also build for a few non-M5 display boards that use the very
 * same chips with other pins (Guition JC3248W535, Waveshare ESP32-Touch-LCD-3.5, the 1.54"
 * Waveshare and Spotpear ESP32-S3 boards). Nothing the bootloader reports tells them apart
 * from an M5Stack, so [candidates] lists every build the chip can run, M5Stack first, and
 * the UI lets the user switch when there is more than one.
 */
object DeviceModel {

    private const val PATH_CORE_S3 = "CoreS3"
    private const val PATH_BASIC_4MB = "Basic_4MB"
    private const val PATH_ESP32_16MB = "ESP32_16MB"
    private const val PATH_JC3248W535 = "JC3248W535"
    private const val PATH_WS_TOUCHLCD35 = "WS_TouchLCD35"
    private const val PATH_WS_LCD154 = "WS_LCD154"
    private const val PATH_SP_LCD154 = "SP_LCD154"

    /** The M5Stack builds: the default choice for their chip. */
    private val M5_PATHS = setOf(PATH_CORE_S3, PATH_BASIC_4MB, PATH_ESP32_16MB)

    /** The variant subdirectories this app knows how to match a device to. */
    val KNOWN_PATHS = M5_PATHS + setOf(PATH_JC3248W535, PATH_WS_TOUCHLCD35, PATH_WS_LCD154, PATH_SP_LCD154)

    private const val MB = 1 shl 20

    /** What a build is for, as shown in the board picker. */
    private val BOARD_LABELS = mapOf(
        PATH_BASIC_4MB to "M5Stack Basic (pre-2020.5, no PSRAM)",
        PATH_ESP32_16MB to "M5Stack Basic 16MB / Fire / Core2",
        PATH_WS_TOUCHLCD35 to "Waveshare ESP32-Touch-LCD-3.5",
        PATH_CORE_S3 to "M5Stack CoreS3",
        PATH_JC3248W535 to "Guition JC3248W535 3.5\"",
        PATH_WS_LCD154 to "Waveshare ESP32-S3-LCD-1.54 / Touch-LCD-1.54",
        PATH_SP_LCD154 to "Spotpear ESP32-S3-LCD-1.54 \"MUMA\"",
    )

    fun boardLabel(path: String): String = BOARD_LABELS[path] ?: path

    fun isM5Stack(path: String): Boolean = path in M5_PATHS

    /** Human-readable name for what is plugged in, for the confirmation screen. */
    fun describe(chip: Chip, flashSize: Int): String = when {
        chip == Chip.ESP32S3 -> "M5Stack CoreS3"
        chip == Chip.ESP32 && flashSize <= 4 * MB -> "M5Stack Basic (pre-2020.5, no PSRAM)"
        chip == Chip.ESP32 -> "M5Stack Basic 16MB / Fire / Core2"
        else -> chip.displayName
    }

    /** The build paths a chip can run, in picker order: the M5Stack model first. */
    private fun pathsFor(chip: Chip, flashSize: Int): List<String> = when {
        chip == Chip.ESP32S3 -> listOf(PATH_CORE_S3, PATH_JC3248W535, PATH_WS_LCD154, PATH_SP_LCD154)
        chip == Chip.ESP32 && flashSize <= 4 * MB -> listOf(PATH_BASIC_4MB)
        chip == Chip.ESP32 && flashSize >= 16 * MB -> listOf(PATH_ESP32_16MB, PATH_WS_TOUCHLCD35)
        else -> throw IllegalStateException(
            "No firmware exists for a ${chip.displayName} with ${FlashSizes.format(flashSize)} of flash."
        )
    }

    /**
     * Every manifest entry this device can run, M5Stack build first, or throws with a
     * message worth showing. The first entry is what [select] flashes unless the user picks
     * another board.
     */
    fun candidates(chip: Chip, flashSize: Int, variants: List<FirmwareVariant>): List<FirmwareVariant> {
        val paths = pathsFor(chip, flashSize)
        val found = paths.mapNotNull { path -> variants.firstOrNull { it.path == path } }
        if (found.isEmpty()) {
            throw IllegalStateException("The firmware repository has no \"${paths.first()}\" build.")
        }
        // The manifest states the chip each build targets; refuse to flash a mismatch
        // rather than brick the device on a repository change.
        for (variant in found) {
            check(variant.chip == chip) {
                "Firmware \"${variant.path}\" targets ${variant.chip.displayName}, but this is a ${chip.displayName}."
            }
        }
        return found
    }

    /** The default manifest entry for this device (the M5Stack build when the repository has one). */
    fun select(chip: Chip, flashSize: Int, variants: List<FirmwareVariant>): FirmwareVariant =
        candidates(chip, flashSize, variants).first()
}
