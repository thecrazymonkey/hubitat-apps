/**
 * Yeelight WiFi Bulb — Hubitat Driver
 * LAN control via Yeelight JSON-RPC over TCP port 55443
 *
 * Namespace : thecrazymonkey
 * Author    : Ivan
 */

import groovy.json.JsonSlurper
import groovy.json.JsonOutput
import groovy.transform.Field
import hubitat.helper.ColorUtils

metadata {
    definition(
        name      : "Yeelight WiFi Bulb",
        namespace : "thecrazymonkey",
        author    : "Ivan",
        description: "LAN control for Yeelight smart bulbs via TCP port 55443"
    ) {
        capability "Switch"
        capability "Light"
        capability "SwitchLevel"
        capability "ColorControl"
        capability "ColorTemperature"
        capability "ColorMode"
        capability "Refresh"
        capability "Initialize"

        command "toggle"
        command "poll"
        command "configure"

        attribute "connection",  "string"   // "connected" / "disconnected"
    }

    preferences {
        input name: "ipAddress",
              type: "text",
              title: "Bulb IP Address",
              description: "Local IP address of the Yeelight bulb",
              required: true

        input name: "transitionTime",
              type: "number",
              title: "Transition Time (ms)",
              description: "Smooth transition duration in milliseconds (minimum 30)",
              defaultValue: 400,
              required: false

        input name: "pollInterval",
              type: "enum",
              title: "Poll Interval",
              options: ["0":"Disabled", "1":"1 minute", "5":"5 minutes", "10":"10 minutes", "30":"30 minutes"],
              defaultValue: "5",
              required: false

        input name: "logEnable",
              type: "bool",
              title: "Enable Debug Logging",
              defaultValue: false

        input name: "txtEnable",
              type: "bool",
              title: "Enable Description Text Logging",
              defaultValue: true
    }
}

@Field static final Integer YEELIGHT_PORT      = 55443
@Field static final Integer CT_MIN             = 1700
@Field static final Integer CT_MAX             = 6500
@Field static final Integer RECONNECT_DELAY    = 30
@Field static final Integer HEALTH_CHECK_SECS  = 60   // how often checkConnectionHealth() runs
@Field static final Integer MIN_STALE_THRESHOLD = 180 // floor, seconds, even at fast poll intervals
@Field static final Double  HUE_SCALE          = 3.59

// ---------------------------------------------------------------------------
// Lifecycle
// ---------------------------------------------------------------------------

def installed() {
    logDebug "installed()"
    initialize()
}

def updated() {
    logDebug "updated()"
    initialize()
}

def configure() {
    logDebug "configure()"
    initialize()
}

def initialize() {
    logDebug "initialize()"

    atomicState.rpc            = [nextId: 1, cmds: [:]]
    atomicState.retrying       = false
    atomicState.lastResponseTs = 0

    unschedule()

    try { telnetClose() } catch (e) { /* ignore if not open */ }
    pauseExecution(500)

    connectTelnet()
    schedulePoll()
    runEvery1Minute("checkConnectionHealth")
}

// ---------------------------------------------------------------------------
// Telnet connection management
// ---------------------------------------------------------------------------

def connectTelnet() {
    if (!ipAddress) {
        log.warn "${device.displayName}: IP address not configured — skipping telnet connect"
        return
    }
    if (!(ipAddress ==~ /^\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}$/)) {
        log.error "${device.displayName}: invalid IP address '${ipAddress}' — skipping telnet connect"
        return
    }
    logDebug "connectTelnet() → ${ipAddress}:${YEELIGHT_PORT}"
    // Yeelight's TCP JSON-RPC listener never sends an unsolicited banner, so
    // Hubitat's telnetConnect() — which waits to hear from the far end before
    // it considers the session live — reliably reports "connect timed out"
    // here even when the underlying TCP connection is fine and commands sent
    // via sendJsonRpc() still get real replies. Its outcome is informational
    // only now; `connection` is derived from actual traffic (see parse() /
    // checkConnectionHealth()), not from this call succeeding or throwing.
    try {
        telnetConnect([termChars: [13, 10]], ipAddress, YEELIGHT_PORT, null, null)
    } catch (e) {
        logDebug "connectTelnet() reported '${e.message}' — ignoring, connection state is response-driven"
    }
    runIn(2, "refresh")
    scheduleReconnect()
}

def telnetStatus(String status) {
    log.warn "${device.displayName}: telnetStatus — ${status}"
    // Don't flip `connection` from a teardown callback — see connectTelnet()
    // for why that signal isn't trustworthy for this device. Just clean up
    // and try again; checkConnectionHealth() is what actually declares us
    // disconnected, based on whether replies have stopped arriving.
    if (atomicState.retrying) atomicState.retrying = false
    try { telnetClose() } catch (e) { /* ignore */ }
    scheduleReconnect()
}

def scheduleReconnect() {
    logDebug "scheduleReconnect() in ${RECONNECT_DELAY}s"
    runIn(RECONNECT_DELAY, "connectTelnet")
}

// Response-driven connection health. telnetConnect()/telnetStatus() outcomes
// are not reliable signals for this device (see connectTelnet()), so
// `connection` is instead based on how long it's been since the bulb last
// actually replied to something (tracked in parse()).
def checkConnectionHealth() {
    Long last = (atomicState.lastResponseTs ?: 0) as Long
    Integer pollMinutes  = (pollInterval ?: "5") as Integer
    Integer thresholdSec = Math.max(MIN_STALE_THRESHOLD, pollMinutes * 60 * 3)
    Boolean stale = (now() - last) > (thresholdSec * 1000L)

    if (stale && device.currentValue("connection") != "disconnected") {
        logDebug "checkConnectionHealth: no response in >${thresholdSec}s — marking disconnected"
        sendEvent(name: "connection", value: "disconnected")
    }
}

// ---------------------------------------------------------------------------
// Outgoing message helpers
// ---------------------------------------------------------------------------

// Note: atomicState read-modify-write is not truly atomic (TOCTOU race).
// Concurrent threads may read the same nextId or overwrite each other's
// cmds entries. This is an accepted Hubitat platform limitation.
private void sendJsonRpc(String method, List params, Map pendingMeta) {
    Map rpc = atomicState.rpc ?: [nextId: 1, cmds: [:]]
    Integer id = (rpc.nextId ?: 1) as Integer
    rpc.nextId = id + 1
    Map pending = (rpc.cmds ?: [:]) as Map
    pending[id.toString()] = pendingMeta + [ts: now()]
    rpc.cmds = pending
    atomicState.rpc = rpc

    Map msg = [id: id, method: method, params: params]
    String json = JsonOutput.toJson(msg)
    logDebug "sendJsonRpc → ${json}"
    sendHubCommand(new hubitat.device.HubAction("${json}\r\n", hubitat.device.Protocol.TELNET))
}

private void sendCommand(String method, List params) {
    sendJsonRpc(method, params, [method: method, params: params])
}

private void sendGetProp(List propNames) {
    sendJsonRpc("get_prop", propNames, [method: "get_prop", props: propNames])
}

// ---------------------------------------------------------------------------
// Incoming message parsing
// ---------------------------------------------------------------------------

def parse(String msg) {
    logDebug "parse ← ${msg}"

    // Any message the bulb actually sends us is proof of connectivity — this
    // is the authoritative signal, not telnetConnect()'s own outcome.
    atomicState.lastResponseTs = now()
    if (device.currentValue("connection") != "connected") {
        sendEvent(name: "connection", value: "connected")
    }

    Map data
    try {
        data = new JsonSlurper().parseText(msg)
    } catch (e) {
        log.error "${device.displayName}: JSON parse error — ${e.message} | raw: ${msg}"
        return
    }

    if (data.containsKey("error")) {
        handleErrorResponse(data)
    } else if (data.containsKey("result")) {
        handleCommandResponse(data)
    } else if (data.method == "props") {
        handlePropsNotification(data.params)
    }
}

def handleErrorResponse(Map data) {
    Integer code = data.error?.code as Integer
    String message = data.error?.message ?: "unknown"

    // id:null "invalid command" is a known Yeelight firmware quirk — ignore
    if (data.id == null) {
        logDebug "ignoring id:null error (${code}: ${message})"
        return
    }

    String idStr = data.id.toString()
    Map rpc = atomicState.rpc ?: [nextId: 1, cmds: [:]]
    Map pending = (rpc.cmds ?: [:]) as Map
    Map cmd = pending[idStr]
    String method = cmd?.method ?: "unknown"

    pending.remove(idStr)
    purgeStalePendingCmds(pending)
    rpc.cmds = pending
    atomicState.rpc = rpc

    // Error -5000 means the bulb is off — use set_scene to atomically power
    // on and apply the setting in one command (no timing race).
    if (code == -5000 && cmd?.params && !atomicState.retrying) {
        atomicState.retrying = true
        List origParams = cmd.params as List
        List sceneParams = buildSceneParams(method, origParams)
        if (sceneParams) {
            log.info "${device.displayName}: '${method}' failed (bulb off) — retrying via set_scene"
            sendCommand("set_scene", sceneParams)
            sendEvent(name: "switch", value: "on")
        } else {
            log.warn "${device.displayName}: '${method}' failed (bulb off) — cannot build set_scene, giving up"
            atomicState.retrying = false
        }
        return
    }

    if (atomicState.retrying) {
        log.warn "${device.displayName}: set_scene retry of '${method}' also failed — error ${code}: ${message}"
        atomicState.retrying = false
        return
    }

    log.warn "${device.displayName}: command '${method}' (id:${idStr}) failed — error ${code}: ${message}"
}

private List buildSceneParams(String method, List origParams) {
    Integer level = (device.currentValue("level") ?: 100) as Integer
    switch (method) {
        case "set_ct_abx":
            // set_scene "ct" <ct_value> <brightness>
            return ["ct", origParams[0] as Integer, level]

        case "set_hsv":
            // set_scene "hsv" <hue> <sat> <brightness>
            return ["hsv", origParams[0] as Integer, origParams[1] as Integer, level]

        case "set_bright":
            Integer b = origParams[0] as Integer
            String mode = device.currentValue("colorMode") ?: "CT"
            if (mode == "HSV") {
                Integer hue = hubToYeelightHue((device.currentValue("hue") ?: 0) as Integer)
                Integer sat = (device.currentValue("saturation") ?: 100) as Integer
                return ["hsv", hue, sat, b]
            } else {
                Integer ct = clamp((device.currentValue("colorTemperature") ?: 4000) as Integer, CT_MIN, CT_MAX)
                return ["ct", ct, b]
            }

        default:
            return null
    }
}

def handleCommandResponse(Map data) {
    String idStr = data.id?.toString()
    if (!idStr) return

    // Successful response clears retry state
    if (atomicState.retrying) {
        atomicState.retrying = false
    }

    Map rpc = atomicState.rpc ?: [nextId: 1, cmds: [:]]
    Map pending = (rpc.cmds ?: [:]) as Map
    Map cmd     = pending[idStr]

    pending.remove(idStr)
    purgeStalePendingCmds(pending)
    rpc.cmds = pending
    atomicState.rpc = rpc

    if (!cmd) return

    if (cmd.method == "get_prop") {
        List propNames = cmd.props
        List results   = data.result
        if (propNames && results && propNames.size() == results.size()) {
            Map props = [:]
            propNames.eachWithIndex { name, i -> props[name] = results[i] }
            handlePropsNotification(props)
        }
    }
}

def handlePropsNotification(Map props) {
    logDebug "handlePropsNotification: ${props}"

    if (props.containsKey("power"))      updateSwitchState(props.power as String)
    if (props.containsKey("bright"))     safeInteger(props.bright)?.with { updateLevel(it) }
    if (props.containsKey("ct"))         safeInteger(props.ct)?.with { updateColorTemp(it) }
    if (props.containsKey("rgb"))        safeLong(props.rgb)?.with { updateRgb(it) }
    if (props.containsKey("hue"))        safeInteger(props.hue)?.with { updateHue(it) }
    if (props.containsKey("sat"))        safeInteger(props.sat)?.with { updateSaturation(it) }
    if (props.containsKey("color_mode")) safeInteger(props.color_mode)?.with { updateColorMode(it) }

    // recompute colorName once after all HSV-affecting props are applied
    if (props.containsKey("rgb") || props.containsKey("hue") || props.containsKey("sat")) {
        setGenericColorNameFromHSV(
            (device.currentValue("hue", true)        ?: 0)   as Integer,
            (device.currentValue("saturation", true) ?: 100) as Integer)
    }
}

// ---------------------------------------------------------------------------
// State update helpers
// ---------------------------------------------------------------------------

def updateSwitchState(String power) {
    String value = (power == "on") ? "on" : "off"
    descLog "${device.displayName} switch is ${value}"
    sendEvent(name: "switch", value: value)
}

def updateLevel(Integer bright) {
    descLog "${device.displayName} level is ${bright}%"
    sendEvent(name: "level", value: bright, unit: "%")
}

def updateColorTemp(Integer ct) {
    if (ct == 0) return
    Integer kelvin = clamp(ct, CT_MIN, CT_MAX)
    descLog "${device.displayName} color temperature is ${kelvin}K"
    sendEvent(name: "colorTemperature", value: kelvin, unit: "K")
    setGenericColorName(kelvin)
}

def updateRgb(Long rgb) {
    if (rgb == 0) return
    Integer r = ((rgb >> 16) & 0xFF) as Integer
    Integer g = ((rgb >> 8)  & 0xFF) as Integer
    Integer b = (rgb & 0xFF)          as Integer
    List<Double> hsv = ColorUtils.rgbToHSV([r, g, b])
    Integer hubHue = Math.round(hsv[0]) as Integer
    Integer sat    = Math.round(hsv[1]) as Integer
    descLog "${device.displayName} RGB (${r},${g},${b}) → hue ${hubHue}, sat ${sat}"
    sendEvent(name: "hue",        value: hubHue)
    sendEvent(name: "saturation", value: sat)
}

def updateHue(Integer hue) {
    Integer hubHue = yeelightToHubHue(hue)
    descLog "${device.displayName} hue is ${hubHue}"
    sendEvent(name: "hue", value: hubHue)
}

def updateSaturation(Integer sat) {
    descLog "${device.displayName} saturation is ${sat}"
    sendEvent(name: "saturation", value: sat)
}

def updateColorMode(Integer mode) {
    String modeStr = [1: "RGB", 2: "CT", 3: "HSV"].get(mode, "CT")
    descLog "${device.displayName} color mode is ${modeStr}"
    sendEvent(name: "colorMode", value: modeStr)
}

// ---------------------------------------------------------------------------
// Commands
// ---------------------------------------------------------------------------

def on() {
    logDebug "on()"
    sendEvent(name: "switch", value: "on")   // optimistic
    sendCommand("set_power", ["on", "smooth", resolveDuration()])
}

def off() {
    logDebug "off()"
    sendEvent(name: "switch", value: "off")  // optimistic
    sendCommand("set_power", ["off", "smooth", resolveDuration()])
}

def toggle() {
    logDebug "toggle()"
    String current = device.currentValue("switch") ?: "off"
    sendEvent(name: "switch", value: (current == "on") ? "off" : "on") // optimistic
    sendCommand("toggle", [])
}

def setLevel(BigDecimal level, BigDecimal rate = null) {
    logDebug "setLevel(${level}, ${rate})"
    Integer bright = clamp(Math.round(level) as Integer, 0, 100)
    if (bright == 0) {
        off()
        return
    }

    sendEvent(name: "level", value: bright, unit: "%")
    sendCommand("set_bright", [bright, "smooth", resolveDuration(rate)])
}

def setHue(BigDecimal hue) {
    logDebug "setHue(${hue})"
    applyHsv(clamp(Math.round(hue) as Integer, 0, 100),
             (device.currentValue("saturation") ?: 100) as Integer)
}

def setSaturation(BigDecimal saturation) {
    logDebug "setSaturation(${saturation})"
    applyHsv((device.currentValue("hue") ?: 0) as Integer,
             clamp(Math.round(saturation) as Integer, 0, 100))
}

def setColor(Map colorMap) {
    logDebug "setColor(${colorMap})"
    applyHsv((colorMap.hue ?: 0) as Integer, (colorMap.saturation ?: 100) as Integer)
    if (colorMap.level != null) {
        setLevel(colorMap.level as BigDecimal)
    }
}

// optimistic events + set_hsv command shared by setHue/setSaturation/setColor
private void applyHsv(Integer hubHue, Integer sat) {
    sendEvent(name: "hue",        value: hubHue)
    sendEvent(name: "saturation", value: sat)
    sendEvent(name: "colorMode",  value: "HSV")
    setGenericColorNameFromHSV(hubHue, sat)
    sendCommand("set_hsv", [hubToYeelightHue(hubHue), sat, "smooth", resolveDuration()])
}

def setColorTemperature(BigDecimal temperature, BigDecimal level = null, BigDecimal rate = null) {
    logDebug "setColorTemperature(${temperature}, ${level}, ${rate})"

    Integer ct = clamp(Math.round(temperature) as Integer, CT_MIN, CT_MAX)
    sendEvent(name: "colorTemperature", value: ct, unit: "K")
    sendEvent(name: "colorMode",        value: "CT")
    sendCommand("set_ct_abx", [ct, "smooth", resolveDuration(rate)])
    if (level != null) {
        setLevel(level)
    }
}

def refresh() {
    logDebug "refresh()"
    sendGetProp(["power", "bright", "ct", "rgb", "hue", "sat", "color_mode"])
}

def poll() {
    logDebug "poll()"
    refresh()
}

// ---------------------------------------------------------------------------
// Polling scheduler
// ---------------------------------------------------------------------------

def schedulePoll() {
    String interval = pollInterval ?: "5"
    switch (interval) {
        case "1":  runEvery1Minute("poll");   break
        case "5":  runEvery5Minutes("poll");  break
        case "10": runEvery10Minutes("poll"); break
        case "30": runEvery30Minutes("poll"); break
        case "0":  logDebug "polling disabled"; break
    }
}

// ---------------------------------------------------------------------------
// Utility helpers
// ---------------------------------------------------------------------------

// mutates the detached copy only — caller must reassign atomicState.rpc to persist
private void purgeStalePendingCmds(Map pending) {
    Long cutoff = now() - 30000
    pending.entrySet().removeIf { it.value.ts != null && it.value.ts < cutoff }
}

private Integer safeInteger(Object val) {
    String s = val?.toString()?.trim()
    return s?.isInteger() ? s.toInteger() : null
}

private Long safeLong(Object val) {
    String s = val?.toString()?.trim()
    return s?.isLong() ? s.toLong() : null
}

private Integer clamp(Integer value, Integer min, Integer max) {
    return Math.min(max, Math.max(min, value))
}

private Integer hubToYeelightHue(Integer h) { Math.round(h * HUE_SCALE) as Integer }
private Integer yeelightToHubHue(Integer h)  { Math.round(h / HUE_SCALE) as Integer }

private Integer resolveDuration(BigDecimal rate = null) {
    Math.max(30, (rate != null ? Math.round(rate * 1000) : (transitionTime ?: 400)) as Integer)
}

private void setGenericColorName(Integer kelvin) {
    String name
    if      (kelvin <= 2000)  name = "Candlelight"
    else if (kelvin <= 2500)  name = "Warm White"
    else if (kelvin <= 3000)  name = "Incandescent"
    else if (kelvin <= 3500)  name = "Soft White"
    else if (kelvin <= 4000)  name = "Neutral White"
    else if (kelvin <= 5000)  name = "Cool White"
    else if (kelvin <= 6000)  name = "Daylight"
    else                      name = "Bright Daylight"
    sendEvent(name: "colorName", value: name)
}

private void setGenericColorNameFromHSV(Integer hue, Integer sat) {
    if (sat < 10) {
        sendEvent(name: "colorName", value: "White")
        return
    }
    String name
    if      (hue < 4  || hue >= 96)  name = "Red"
    else if (hue < 13)               name = "Orange"
    else if (hue < 21)               name = "Yellow"
    else if (hue < 46)               name = "Green"
    else if (hue < 63)               name = "Cyan"
    else if (hue < 79)               name = "Blue"
    else if (hue < 88)               name = "Violet"
    else                             name = "Pink"
    sendEvent(name: "colorName", value: name)
}

// Object param keeps caller GStrings lazy — interpolation only happens when enabled
private void logDebug(Object msg) {
    if (logEnable) log.debug "${device.displayName}: ${msg}"
}

private void descLog(String msg) {
    if (txtEnable) log.info msg
}
