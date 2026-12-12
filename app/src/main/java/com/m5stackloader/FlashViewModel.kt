/*
 * M5StackLoader - flash M5_NightscoutMon onto an M5Stack from Android.
 * Copyright (C) 2026 Patrick Sonnerat <psonnera>
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later version.
 */
package com.m5stackloader

import android.app.Application
import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.m5stackloader.esp.Chip
import com.m5stackloader.esp.DeviceName
import com.m5stackloader.esp.EspLoader
import com.m5stackloader.esp.FlashSizes
import com.m5stackloader.esp.NvsImage
import com.m5stackloader.esp.StubFlasher
import com.m5stackloader.esp.UsbDevices
import com.m5stackloader.esp.UsbSerialTransport
import com.m5stackloader.firmware.DeviceModel
import com.m5stackloader.firmware.FirmwareRepository
import com.m5stackloader.firmware.FirmwareVariant
import com.m5stackloader.firmware.PartitionTable
import com.m5stackloader.wifi.MdnsResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Which firmware source the user chose on the opening screen. */
enum class FlashMode { NIGHTSCOUT, XDRIP, CUSTOM }

sealed interface UiState {
    /** The opening screen: pick a firmware source before anything else happens. */
    data object ChoosingMode : UiState

    /** The custom-firmware screen: the user types a GitHub repository URL. */
    data class EnteringRepo(val error: String? = null) : UiState

    /** Nothing plugged in, or waiting for the user to allow access to it. */
    data class WaitingForDevice(val message: String) : UiState

    data class Busy(val message: String, val percent: Int? = null) : UiState

    /**
     * Device identified and firmware chosen; one tap away from flashing. [boards] lists the
     * builds this chip can run (M5Stack first); with more than one the screen shows a picker
     * and [selectedBoard] indexes the current choice.
     */
    data class Ready(
        val model: String,
        val chipAndFlash: String,
        val firmwareName: String,
        val firmwareVersion: String,
        val boards: List<String> = emptyList(),
        val selectedBoard: Int = 0,
    ) : UiState

    data class Done(val model: String, val wifiConfigured: Boolean = false) : UiState

    data class Failed(val message: String) : UiState
}

/** What the user typed on the Ready screen; null means "don't touch Wi-Fi". */
data class WifiCredentials(val ssid: String, val password: String)

class FlashViewModel(application: Application) : AndroidViewModel(application) {

    private val _state = MutableStateFlow<UiState>(UiState.ChoosingMode)
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    /** Root of the on-disk firmware cache; a subdirectory per mode keeps sources apart. */
    private val cacheRoot = File(application.cacheDir, "firmware")

    /** Which firmware source is in play, and the repository fetching it. Both are set the
     *  moment a mode is chosen (the custom repository only once its URL resolves). */
    private var mode: FlashMode? = null
    private var repository = FirmwareRepository(File(cacheRoot, "nightscout"))

    /** The chosen firmware source, for the Activity to branch Wi-Fi/EULA behaviour on. */
    fun currentMode(): FlashMode? = mode

    private var transport: UsbSerialTransport? = null
    private var loader: EspLoader? = null
    private var job: Job? = null

    // Resolving a custom repository runs on its own handle, not [job]: it finishes by
    // moving to WaitingForDevice, and the detection the Activity starts on that transition
    // must not be rejected as "already busy" by a [job] guard that saw this coroutine.
    private var resolveJob: Job? = null

    // What detection found, held for the flash step.
    private var chip: Chip? = null
    private var flashSize = 0
    private var variant: FirmwareVariant? = null
    private var candidates: List<FirmwareVariant> = emptyList()
    private var deviceMac: ByteArray? = null
    private var modelName = ""

    /**
     * Records the chosen firmware source. Nightscout and xDripMon have fixed repositories,
     * so they go straight to waiting for a device; the custom source needs a URL first.
     */
    fun selectMode(selected: FlashMode) {
        mode = selected
        when (selected) {
            FlashMode.NIGHTSCOUT -> {
                repository = FirmwareRepository(File(cacheRoot, "nightscout"))
                _state.value = UiState.WaitingForDevice(PLUG_IN_PROMPT)
            }
            FlashMode.XDRIP -> {
                repository = FirmwareRepository(File(cacheRoot, "xdrip"), XDRIP_BASE_URL)
                _state.value = UiState.WaitingForDevice(PLUG_IN_PROMPT)
            }
            FlashMode.CUSTOM -> _state.value = UiState.EnteringRepo()
        }
    }

    /**
     * Resolves a user-entered GitHub repository into a firmware source. Accepts a
     * `https://github.com/<owner>/<repo>` URL, probes `main` then `master` for a
     * `Binaries/firmware.json` that names at least one supported device build, and only
     * then moves on to detection. Anything wrong sends the user back to the input with a
     * message rather than failing mid-flash.
     */
    fun submitCustomRepo(url: String) {
        if (job?.isActive == true || resolveJob?.isActive == true) return
        val slug = parseRepoSlug(url)
        if (slug == null) {
            _state.value = UiState.EnteringRepo(REPO_FORMAT_ERROR)
            return
        }

        resolveJob = viewModelScope.launch {
            _state.value = UiState.Busy("Checking the repository...")
            val cache = File(cacheRoot, "custom/${slug.replace('/', '_')}")
            var resolved: FirmwareRepository? = null
            for (branch in CUSTOM_BRANCHES) {
                val candidate = FirmwareRepository(cache, customBaseUrl(slug, branch))
                val variants = runCatching { candidate.fetchManifest() }.getOrNull() ?: continue
                if (variants.any { it.path in DeviceModel.KNOWN_PATHS }) {
                    resolved = candidate
                    note("Using firmware from github.com/$slug ($branch).")
                    break
                }
            }

            if (resolved == null) {
                _state.value = UiState.EnteringRepo(REPO_CONTENT_ERROR)
            } else {
                repository = resolved
                _state.value = UiState.WaitingForDevice(PLUG_IN_PROMPT)
            }
        }
    }

    /** Returns to the opening screen, abandoning any device and chosen source. */
    fun backToChooser() {
        job?.cancel()
        resolveJob?.cancel()
        closeDevice()
        mode = null
        _state.value = UiState.ChoosingMode
    }

    /** Identifies the attached device and works out which firmware it needs. */
    fun startDetection(device: UsbDevice) {
        if (job?.isActive == true) return
        job = viewModelScope.launch {
            try {
                _state.value = UiState.Busy("Connecting to the device...")
                _log.value = emptyList()

                val espLoader = withContext(Dispatchers.IO) { openDevice(device) }

                _state.value = UiState.Busy("Identifying the device...")
                val detectedChip = withContext(Dispatchers.IO) {
                    espLoader.connect()
                    val c = espLoader.detectChip()
                    espLoader.spiAttach()
                    espLoader.detectFlashSize()
                    c
                }
                chip = detectedChip
                flashSize = espLoader.flashSize
                modelName = DeviceModel.describe(detectedChip, flashSize)

                // Used to give the device a unique name (see DeviceName); non-fatal if it
                // fails, we just fall back to the legacy shared "m5ns" name.
                deviceMac = withContext(Dispatchers.IO) {
                    runCatching { espLoader.readMac() }
                        .onFailure { note("Could not read the device's MAC address: ${it.message}") }
                        .getOrNull()
                }

                _state.value = UiState.Busy("Looking up the firmware...")
                val variants = repository.fetchManifest()
                val options = DeviceModel.candidates(detectedChip, flashSize, variants)
                candidates = options
                applyVariant(options.first())
                if (options.size > 1) {
                    note("This chip is used by ${options.size} supported boards - pick yours before flashing.")
                }
                _state.value = readyState()
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    /** The user picked another board on the Ready screen: flash that build instead. */
    fun selectBoard(index: Int) {
        if (_state.value !is UiState.Ready) return
        val chosen = candidates.getOrNull(index) ?: return
        if (chosen === variant) return
        applyVariant(chosen)
        _state.value = readyState()
    }

    /** Settles on [selected]; the model name follows it, since a non-M5 board is not what
     *  [DeviceModel.describe] assumed from the chip alone. */
    private fun applyVariant(selected: FirmwareVariant) {
        variant = selected
        val c = chip
        modelName = if (DeviceModel.isM5Stack(selected.path) && c != null) {
            DeviceModel.describe(c, flashSize)
        } else {
            DeviceModel.boardLabel(selected.path)
        }
        note("Firmware: ${selected.name} (${selected.version})")
    }

    private fun readyState(): UiState.Ready {
        val selected = variant!!
        return UiState.Ready(
            model = modelName,
            chipAndFlash = "${chip?.displayName}, ${FlashSizes.format(flashSize)} flash",
            firmwareName = selected.name,
            firmwareVersion = selected.version,
            boards = candidates.map { DeviceModel.boardLabel(it.path) },
            selectedBoard = candidates.indexOf(selected).coerceAtLeast(0),
        )
    }

    /** Downloads the binaries and burns them. Only called after the user confirms. */
    fun flash(wifi: WifiCredentials? = null) {
        val espLoader = loader ?: return
        val selected = variant ?: return
        val target = chip ?: return
        if (job?.isActive == true) return

        job = viewModelScope.launch {
            try {
                _state.value = UiState.Busy("Downloading firmware...")
                val parts = repository.fetchBinaries(selected) { downloaded, done, total ->
                    _state.value = UiState.Busy("Downloading firmware ($done/$total)...")
                    note("Downloaded file $done of $total (${downloaded / 1024} KB)")
                }

                val nvsPartition = PartitionTable.findNvs(parts.firstOrNull { it.offset == 0x8000 }?.bytes)
                val wifiEntries = wifi?.let { wifiNvsEntries(it) }

                // The NVS image is always a whole partition, whether merged or freshly built, so
                // the progress total is stable even though the image itself is decided mid-flash.
                val totalBytes = parts.sumOf { it.bytes.size } + (if (wifiEntries != null) nvsPartition.size else 0)
                var writtenBefore = 0

                withContext(Dispatchers.IO) {
                    _state.value = UiState.Busy("Preparing the device...", 0)

                    // Start from a chip we have just reset, not from whatever state detection
                    // left it in: the Ready screen can sit for minutes, and anything detection
                    // did to the ROM would otherwise be inherited by the burn.
                    espLoader.connect()
                    espLoader.detectChip()

                    // The stub is Espressif's own fast flasher; if it refuses to start we can
                    // still flash with the ROM bootloader, just more slowly. But we cannot
                    // simply carry on: by the time the stub fails to announce itself, the ROM
                    // has already jumped into it, and a half-started stub answers in a
                    // different dialect than the ROM does. Reset the chip back into its ROM
                    // bootloader so the fallback starts from a state we understand.
                    try {
                        val stub = StubFlasher.load(getApplication<Application>().assets, target)
                        espLoader.runStub(stub)
                    } catch (e: Exception) {
                        note("Falling back to the slower ROM flasher: ${e.message}")
                        espLoader.connect()
                        espLoader.detectChip()
                    }

                    espLoader.changeBaud(EspLoader.ESP_FLASH_BAUD)
                    espLoader.spiAttach()
                    espLoader.setFlashParameters(flashSize)

                    // A flash whose block-protection bits are set refuses every erase, and no
                    // retry gets past it. Check before writing rather than after failing.
                    espLoader.unlockFlash()

                    for (part in parts) {
                        espLoader.writeFlash(part.bytes, part.offset) { written, _ ->
                            val overall = (writtenBefore + written) * 100 / totalBytes
                            _state.value = UiState.Busy("Writing ${part.fileName}...", overall)
                        }
                        writtenBefore += part.bytes.size
                    }

                    if (wifiEntries != null) {
                        note("Writing Wi-Fi credentials for network \"${wifi.ssid}\".")
                        // Reads the current nvs partition (same offset/size, since a same-family
                        // reflash keeps the layout) and merges the Wi-Fi keys in; see buildNvsImage.
                        val wifiImage = buildNvsImage(espLoader, nvsPartition, wifiEntries)
                        espLoader.writeFlash(wifiImage, nvsPartition.offset) { written, _ ->
                            val overall = (writtenBefore + written) * 100 / totalBytes
                            _state.value = UiState.Busy("Writing Wi-Fi settings...", overall)
                        }
                    }

                    espLoader.finishFlash()
                    espLoader.hardReset()
                }

                _state.value = UiState.Done(modelName, wifiConfigured = wifiEntries != null)
            } catch (e: Exception) {
                fail(e)
            } finally {
                closeDevice()
            }
        }
    }

    /**
     * The firmware reads Wi-Fi from Preferences namespace "M5NSconfig", keys SSID0/PASS0
     * (M5NSconfig.cpp in M5_NightscoutMon) - PASS0 is omitted for an open network, exactly
     * as the firmware's own saveConfigToFlash() does. Also writes "device_name" (same
     * namespace, same file) so even a device still running older firmware picks up its
     * unique name - see DeviceName.
     */
    private fun wifiNvsEntries(wifi: WifiCredentials): List<NvsImage.Entry> = buildList {
        add(NvsImage.Entry("SSID0", wifi.ssid))
        if (wifi.password.isNotEmpty()) add(NvsImage.Entry("PASS0", wifi.password))
        deviceMac?.let { add(NvsImage.Entry("device_name", DeviceName.deviceName(it))) }
    }

    /**
     * The NVS image to burn to the `nvs` partition. Every other setting a NightscoutMon device
     * holds - Nightscout URL, token, units, alarms - lives in the same "M5NSconfig" namespace,
     * so a from-scratch image would wipe them. When the flasher stub is running we read the
     * current partition back and merge only the Wi-Fi keys in, preserving the rest. If anything
     * about that read/merge does not work out (ROM fallback, a blank or unreadable partition),
     * fall back to the fresh image - the same reset behaviour as before this feature existed.
     */
    private fun buildNvsImage(
        espLoader: EspLoader,
        nvs: PartitionTable.Partition,
        entries: List<NvsImage.Entry>,
    ): ByteArray {
        if (espLoader.isStub) {
            val existing = runCatching { espLoader.readFlash(nvs.offset, nvs.size) }
                .onFailure { note("Could not read the device's current settings: ${it.message}") }
                .getOrNull()
            val merged = existing?.let { NvsImage.merge(it, WIFI_NVS_NAMESPACE, entries) }
            if (merged != null) {
                note("Kept the device's existing settings; only the Wi-Fi network was updated.")
                return merged
            }
            note("Could not preserve the existing settings - they will be reset to defaults.")
        }
        return NvsImage.build(nvs.size, WIFI_NVS_NAMESPACE, entries)
    }

    /**
     * The hostname (without ".local") we expect this device to answer to: derived from its
     * MAC (see DeviceName) when we could read one, otherwise the legacy shared name every
     * device used before per-device names existed.
     */
    fun expectedHostname(): String = deviceMac?.let(DeviceName::hostname) ?: LEGACY_CONFIG_HOSTNAME

    /**
     * The M5Stack's own config web UI, reachable once it has rejoined Wi-Fi with the
     * credentials we just wrote. M5_NightscoutMon advertises only mDNS (no NetBIOS, no
     * `MDNS.addService`), so a bare hostname never resolves on Android and there's no
     * service for NsdManager to discover - we resolve the hostname ourselves and return the
     * IP to open. Polls for a while since the reboot-and-associate dance takes a few seconds,
     * and is bound to the phone's own Wi-Fi network so it works even when mobile data is also
     * active.
     *
     * Tries the derived per-device hostname first, then falls back to the legacy shared
     * "m5ns" name so a device still running firmware from before per-device names is still
     * found (e.g. if we flashed it without Wi-Fi credentials, so it never got a device_name
     * write - see buildWifiNvsImage).
     */
    suspend fun configSiteUrl(): String? = withContext(Dispatchers.IO) {
        val connectivityManager = getApplication<Application>()
            .getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val activeNetwork = connectivityManager.activeNetwork ?: return@withContext null
        val capabilities = connectivityManager.getNetworkCapabilities(activeNetwork)
        val wifiNetwork = activeNetwork.takeIf {
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: return@withContext null

        val candidates = listOf(expectedHostname(), LEGACY_CONFIG_HOSTNAME).distinct()
        note("Looking for ${candidates.joinToString(" or ") { "$it.local" }} on the Wi-Fi network...")
        repeat(CONFIG_PROBE_ATTEMPTS) { attempt ->
            for (hostname in candidates) {
                // Our own resolver first; then, belt and braces, the OS resolver (Android 12+
                // can often do .local itself). Logged distinctly so a bug in our own resolver
                // stays visible in the log instead of being silently masked.
                val address = MdnsResolver.resolve(getApplication(), wifiNetwork, hostname)
                    ?.also { note("Found the device at ${it.hostAddress}.") }
                    ?: systemResolve(wifiNetwork, hostname)
                        ?.also { note("Found the device at ${it.hostAddress} (via the system resolver).") }

                if (address != null) {
                    if (probeConfigSite(wifiNetwork, address)) {
                        return@withContext "http://${address.hostAddress}/"
                    }
                    note("The device is not serving its web page yet, retrying...")
                }
            }
            if ((attempt + 1) % 5 == 0) {
                note("Still looking (attempt ${attempt + 1} of $CONFIG_PROBE_ATTEMPTS)...")
            }
            if (attempt < CONFIG_PROBE_ATTEMPTS - 1) delay(CONFIG_PROBE_INTERVAL_MS)
        }
        note("Could not find the device on the network.")
        null
    }

    private fun systemResolve(network: android.net.Network, hostname: String): java.net.InetAddress? = try {
        network.getAllByName("$hostname.local").firstOrNull { it is java.net.Inet4Address }
    } catch (e: Exception) {
        null
    }

    /**
     * "Is the device's web server up?" as a bare TCP connect to port 80. Deliberately not an
     * HTTP request: this app targets API 28+, where Android's default policy blocks cleartext
     * http:// from app code (so HttpURLConnection would fail unconditionally - the page still
     * opens fine in the browser, which has its own policy), and a TCP accept is also more
     * forgiving than a short HTTP timeout against the ESP32's slow web server.
     */
    private fun probeConfigSite(
        network: android.net.Network,
        address: java.net.InetAddress,
    ): Boolean = try {
        network.socketFactory.createSocket().use { socket ->
            socket.connect(java.net.InetSocketAddress(address, 80), CONFIG_PROBE_TIMEOUT_MS)
            true
        }
    } catch (e: Exception) {
        false
    }

    fun onDeviceDetached() {
        // The Done screen invites the user to unplug; doing so must not wipe it (the
        // config-site offer is still in flight). Plugging a device back in starts a
        // fresh detection cycle from Done just as it would from WaitingForDevice. The
        // opening and repo-entry screens have no device flow to reset either.
        when (_state.value) {
            is UiState.Done, is UiState.ChoosingMode, is UiState.EnteringRepo -> {
                closeDevice()
                return
            }
            else -> {}
        }
        // Don't tear down a repository check in progress (also a Busy state) just because a
        // device was unplugged - it has no device flow to reset.
        if (resolveJob?.isActive == true) {
            closeDevice()
            return
        }
        job?.cancel()
        closeDevice()
        _state.value = UiState.WaitingForDevice(PLUG_IN_PROMPT)
    }

    /** Turns user input into an "owner/repo" slug, or null if it isn't one. */
    private fun parseRepoSlug(input: String): String? {
        val trimmed = input.trim()
            .removePrefix("https://").removePrefix("http://")
            .removePrefix("www.").removePrefix("github.com/")
            .removeSuffix("/").removeSuffix(".git")
        val parts = trimmed.split("/")
        if (parts.size != 2) return null
        val (owner, repo) = parts
        val allowed = Regex("[A-Za-z0-9._-]+")
        return if (allowed.matches(owner) && allowed.matches(repo)) "$owner/$repo" else null
    }

    private fun customBaseUrl(slug: String, branch: String) =
        "https://raw.githubusercontent.com/$slug/$branch/Binaries"

    fun onPermissionDenied() {
        _state.value = UiState.WaitingForDevice(
            "Access to the USB device was denied. Unplug it, plug it back in, and allow access."
        )
    }

    fun reset() {
        job?.cancel()
        closeDevice()
        _state.value = UiState.WaitingForDevice(PLUG_IN_PROMPT)
    }

    private fun openDevice(device: UsbDevice): EspLoader {
        closeDevice()

        val manager = getApplication<Application>()
            .getSystemService(Context.USB_SERVICE) as UsbManager
        val driver = UsbDevices.driverFor(manager, device)
            ?: throw IllegalStateException("This USB device is not a supported M5Stack serial port.")
        val connection = manager.openDevice(device)
            ?: throw IllegalStateException("Could not open the USB device. Unplug it and try again.")

        val newTransport = UsbSerialTransport(driver.ports.first(), device, connection)
        newTransport.open(EspLoader.ESP_ROM_BAUD)
        transport = newTransport

        return EspLoader(newTransport) { line -> note(line) }.also { loader = it }
    }

    private fun closeDevice() {
        transport?.close()
        transport = null
        loader = null
    }

    private fun fail(e: Exception) {
        val message = e.message ?: e.toString()
        note("Error: $message")
        _state.value = UiState.Failed(message)
    }

    private fun note(line: String) {
        _log.value = (_log.value + line).takeLast(MAX_LOG_LINES)
    }

    /** Lets the Activity surface USB-attach diagnostics in the same on-screen log. */
    fun logDiagnostic(line: String) = note(line)

    override fun onCleared() {
        closeDevice()
        super.onCleared()
    }

    companion object {
        // The name every device used before per-device names existed (M5NSconfig.cpp's old
        // fixed "M5NS" default); it's what MDNS.begin() registers as "<deviceName>.local".
        // Kept as a discovery fallback for devices still running old firmware. A device
        // renamed in its own config UI won't be found by either name - same limitation the
        // old hardcoded URL had.
        private const val LEGACY_CONFIG_HOSTNAME = "m5ns"

        // The xDripMon binaries live on the repo's default branch (main), unlike
        // M5_NightscoutMon (master); both keep the same Binaries/ layout.
        private const val XDRIP_BASE_URL =
            "https://raw.githubusercontent.com/psonnera/M5Stack_xDripMon/main/Binaries"

        // A custom repository could use either default-branch convention; try the modern
        // one first.
        private val CUSTOM_BRANCHES = listOf("main", "master")

        private const val REPO_FORMAT_ERROR =
            "Enter a repository as https://github.com/owner/repo"
        private const val REPO_CONTENT_ERROR =
            "That repository has no Binaries/firmware.json with a supported build (Basic_4MB, ESP32_16MB, CoreS3, JC3248W535, WS_TouchLCD35, WS_LCD154 or SP_LCD154)."

        private const val PLUG_IN_PROMPT = "Plug your M5Stack into this phone with a USB cable."
        private const val MAX_LOG_LINES = 200
        private const val WIFI_NVS_NAMESPACE = "M5NSconfig"
        private const val CONFIG_PROBE_ATTEMPTS = 15
        private const val CONFIG_PROBE_INTERVAL_MS = 2000L
        private const val CONFIG_PROBE_TIMEOUT_MS = 2000
    }
}
