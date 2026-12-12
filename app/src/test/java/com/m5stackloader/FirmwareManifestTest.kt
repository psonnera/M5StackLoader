package com.m5stackloader

import com.m5stackloader.esp.Chip
import com.m5stackloader.firmware.DeviceModel
import com.m5stackloader.firmware.FirmwareManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Parses the real Binaries/firmware.json from psonnera/M5_NightscoutMon.
 *
 * The offsets are the point of this test: the CoreS3 bootloader goes at 0x0 while the
 * ESP32 builds put theirs at 0x1000, and getting that wrong produces a device that
 * does not boot.
 */
class FirmwareManifestTest {

    private val manifestJson = """
        [
          {
            "name": "M5_NightscoutMon for 4MB flash (old Basic <=2020.5, no PSRAM)",
            "version": "v1.0.0",
            "path": "Basic_4MB",
            "commands": [
              "--chip esp32 --port %port --baud %baud --before default_reset --after hard_reset write_flash -z --flash_mode dio --flash_freq 80m 0x1000 %PATH\\M5_NightscoutMon.ino.bootloader.bin 0x8000 %PATH\\M5_NightscoutMon.ino.partitions.bin 0x10000 %PATH\\M5_NightscoutMon.ino.bin"
            ]
          },
          {
            "name": "M5_NightscoutMon for 16MB ESP32 (Basic 16MB/v2.7, Fire, all Core2)",
            "version": "v1.0.0",
            "path": "ESP32_16MB",
            "commands": [
              "--chip esp32 --port %port --baud %baud --before default_reset --after hard_reset write_flash -z --flash_mode dio --flash_freq 80m 0x1000 %PATH\\M5_NightscoutMon.ino.bootloader.bin 0x8000 %PATH\\M5_NightscoutMon.ino.partitions.bin 0x10000 %PATH\\M5_NightscoutMon.ino.bin"
            ]
          },
          {
            "name": "M5_NightscoutMon for CoreS3 (ESP32-S3, 16MB)",
            "version": "v1.0.0",
            "path": "CoreS3",
            "commands": [
              "--chip esp32s3 --port %port --baud %baud --before default_reset --after hard_reset write_flash -z --flash_mode dio --flash_freq 80m 0x0 %PATH\\M5_NightscoutMon.ino.bootloader.bin 0x8000 %PATH\\M5_NightscoutMon.ino.partitions.bin 0x10000 %PATH\\M5_NightscoutMon.ino.bin"
            ]
          },
          {
            "name": "M5_NightscoutMon for Guition JC3248W535 (ESP32-S3, 16MB)",
            "version": "v1.0.0",
            "path": "JC3248W535",
            "commands": [
              "--chip esp32s3 --port %port --baud %baud --before default_reset --after hard_reset write_flash -z --flash_mode dio --flash_freq 80m 0x0 %PATH\\M5_NightscoutMon.ino.bootloader.bin 0x8000 %PATH\\M5_NightscoutMon.ino.partitions.bin 0x10000 %PATH\\M5_NightscoutMon.ino.bin"
            ]
          },
          {
            "name": "M5_NightscoutMon for Waveshare ESP32-Touch-LCD-3.5 (ESP32, 16MB)",
            "version": "v1.0.0",
            "path": "WS_TouchLCD35",
            "commands": [
              "--chip esp32 --port %port --baud %baud --before default_reset --after hard_reset write_flash -z --flash_mode dio --flash_freq 80m 0x1000 %PATH\\M5_NightscoutMon.ino.bootloader.bin 0x8000 %PATH\\M5_NightscoutMon.ino.partitions.bin 0x10000 %PATH\\M5_NightscoutMon.ino.bin"
            ]
          },
          {
            "name": "M5_NightscoutMon for Waveshare ESP32-S3-LCD-1.54 (ESP32-S3, 16MB)",
            "version": "v1.0.0",
            "path": "WS_LCD154",
            "commands": [
              "--chip esp32s3 --port %port --baud %baud --before default_reset --after hard_reset write_flash -z --flash_mode dio --flash_freq 80m 0x0 %PATH\\M5_NightscoutMon.ino.bootloader.bin 0x8000 %PATH\\M5_NightscoutMon.ino.partitions.bin 0x10000 %PATH\\M5_NightscoutMon.ino.bin"
            ]
          },
          {
            "name": "M5_NightscoutMon for Spotpear ESP32-S3-LCD-1.54 (ESP32-S3, 16MB)",
            "version": "v1.0.0",
            "path": "SP_LCD154",
            "commands": [
              "--chip esp32s3 --port %port --baud %baud --before default_reset --after hard_reset write_flash -z --flash_mode dio --flash_freq 80m 0x0 %PATH\\M5_NightscoutMon.ino.bootloader.bin 0x8000 %PATH\\M5_NightscoutMon.ino.partitions.bin 0x10000 %PATH\\M5_NightscoutMon.ino.bin"
            ]
          }
        ]
    """.trimIndent()

    private val variants = FirmwareManifest.parse(manifestJson)

    /** The repository as it was before the non-M5 boards: the three M5Stack builds only. */
    private val m5OnlyVariants = variants.filter { it.path in setOf("Basic_4MB", "ESP32_16MB", "CoreS3") }

    @Test
    fun `parses every variant`() {
        assertEquals(7, variants.size)
        assertEquals(
            listOf("Basic_4MB", "ESP32_16MB", "CoreS3", "JC3248W535", "WS_TouchLCD35", "WS_LCD154", "SP_LCD154"),
            variants.map { it.path },
        )
    }

    @Test
    fun `parses chip and the three offsets of an ESP32 build`() {
        val basic = variants.single { it.path == "Basic_4MB" }
        assertEquals(Chip.ESP32, basic.chip)
        assertEquals("v1.0.0", basic.version)
        assertEquals(
            listOf(0x1000, 0x8000, 0x10000),
            basic.parts.map { it.offset },
        )
        assertEquals(
            listOf(
                "M5_NightscoutMon.ino.bootloader.bin",
                "M5_NightscoutMon.ino.partitions.bin",
                "M5_NightscoutMon.ino.bin",
            ),
            basic.parts.map { it.fileName },
        )
    }

    @Test
    fun `CoreS3 bootloader sits at 0x0, not 0x1000`() {
        val coreS3 = variants.single { it.path == "CoreS3" }
        assertEquals(Chip.ESP32S3, coreS3.chip)
        assertEquals(0x0, coreS3.parts.first { it.fileName.contains("bootloader") }.offset)
    }

    @Test
    fun `a 4MB ESP32 gets the Basic build`() {
        val chosen = DeviceModel.select(Chip.ESP32, 4 shl 20, variants)
        assertEquals("Basic_4MB", chosen.path)
    }

    @Test
    fun `a 16MB ESP32 gets the 16MB build`() {
        val chosen = DeviceModel.select(Chip.ESP32, 16 shl 20, variants)
        assertEquals("ESP32_16MB", chosen.path)
    }

    @Test
    fun `an ESP32-S3 gets the CoreS3 build`() {
        val chosen = DeviceModel.select(Chip.ESP32S3, 16 shl 20, variants)
        assertEquals("CoreS3", chosen.path)
    }

    @Test
    fun `an ESP32 with an unexpected flash size is refused rather than guessed at`() {
        assertThrows(IllegalStateException::class.java) {
            DeviceModel.select(Chip.ESP32, 8 shl 20, variants)
        }
    }

    @Test
    fun `an ESP32-S3 can run the CoreS3 and the three S3 display boards, M5Stack first`() {
        val options = DeviceModel.candidates(Chip.ESP32S3, 16 shl 20, variants)
        assertEquals(listOf("CoreS3", "JC3248W535", "WS_LCD154", "SP_LCD154"), options.map { it.path })
    }

    @Test
    fun `a 16MB ESP32 can run the 16MB M5Stack build or the Waveshare 3_5, M5Stack first`() {
        val options = DeviceModel.candidates(Chip.ESP32, 16 shl 20, variants)
        assertEquals(listOf("ESP32_16MB", "WS_TouchLCD35"), options.map { it.path })
    }

    @Test
    fun `a 4MB ESP32 has a single candidate, so no picker`() {
        assertEquals(listOf("Basic_4MB"), DeviceModel.candidates(Chip.ESP32, 4 shl 20, variants).map { it.path })
    }

    @Test
    fun `a repository with only the M5Stack builds offers no non-M5 board`() {
        assertEquals(listOf("CoreS3"), DeviceModel.candidates(Chip.ESP32S3, 16 shl 20, m5OnlyVariants).map { it.path })
        assertEquals(listOf("ESP32_16MB"), DeviceModel.candidates(Chip.ESP32, 16 shl 20, m5OnlyVariants).map { it.path })
    }

    @Test
    fun `a repository with a non-M5 build but no M5Stack build still offers that build`() {
        val onlyWaveshare = variants.filter { it.path == "WS_LCD154" }
        assertEquals("WS_LCD154", DeviceModel.select(Chip.ESP32S3, 16 shl 20, onlyWaveshare).path)
    }

    @Test
    fun `a build whose manifest chip contradicts the device is refused`() {
        val lying = variants.map { if (it.path == "WS_LCD154") it.copy(chip = Chip.ESP32) else it }
        assertThrows(IllegalStateException::class.java) {
            DeviceModel.candidates(Chip.ESP32S3, 16 shl 20, lying)
        }
    }

    @Test
    fun `board labels name the hardware, not the build folder`() {
        assertEquals("M5Stack CoreS3", DeviceModel.boardLabel("CoreS3"))
        assertEquals("Waveshare ESP32-S3-LCD-1.54 / Touch-LCD-1.54", DeviceModel.boardLabel("WS_LCD154"))
        assertEquals("SomethingElse", DeviceModel.boardLabel("SomethingElse"))
    }
}
