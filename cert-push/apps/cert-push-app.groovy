/**
 * Cert Push - receives the hub's HTTPS certificate from a script on the network.
 * Source: https://github.com/thecrazymonkey/hubitat-apps, cert-push/
 *
 * POST install {certificate, privateKey}: save, confirm, then reboot the hub (it
 *   loads a certificate only at boot). A certificate that is already stored is
 *   refused, so one that does not load can never cause a reboot every night.
 * GET status: read-only check that the app can reach the hub's settings.
 *
 * Requests to 127.0.0.1:8080 skip the UI login, so no hub password is needed.
 * Never call /hub/toggleUISSLEnabled: it forces HTTPS for every client.
 */
import groovy.json.JsonOutput
import groovy.transform.Field

@Field static final String HUB = "http://127.0.0.1:8080"

definition(
    name: "Cert Push",
    namespace: "ivank",
    author: "ivan",
    description: "Installs the hub's HTTPS certificate pushed from the local network.",
    category: "Utility",
    iconUrl: "",
    iconX2Url: "",
    iconX3Url: "",
    singleInstance: true,
    oauth: true
)

preferences {
    page(name: "mainPage")
}

mappings {
    path("/install") { action: [POST: "installCertificate"] }
    path("/status") { action: [GET: "status"] }
}

def mainPage() {
    String problem = null
    try {
        if (!state.accessToken) createAccessToken()
    } catch (e) {
        problem = "Enable OAuth for this app in Apps Code, then reopen this page."
    }
    dynamicPage(name: "mainPage", title: "Cert Push", install: true, uninstall: true) {
        section {
            paragraph(problem ?: "App id: " + app.id + "<br>Token: " + state.accessToken)
        }
    }
}

def installed() { }
def updated() { }

def status() {
    try {
        Map hub = hubSettings()
        return reply(200, "certificate stored: " + (hub.certificate ? "yes" : "no") + ", HTTPS only: " + hub.sslEnabled)
    } catch (e) {
        return reply(500, "cannot read the hub settings: " + e.message)
    }
}

def installCertificate() {
    try {
        Map pair = request.JSON
        // Two empty fields would reset the hub to its default certificate.
        if (!pair?.certificate || !pair?.privateKey) return reply(400, "certificate and privateKey are required")
        if (isStored(pair.certificate)) return reply(409, "already stored but not served; not rebooting again, check the hub")

        Map result = null
        httpPost([uri: HUB, path: "/hub/advanced/certificate/saveJson", timeout: 30,
                  requestContentType: "application/x-www-form-urlencoded", contentType: "application/json",
                  body: [certificate: pair.certificate, privateKey: pair.privateKey]]) { result = it.data }
        if (result?.success != true) return reply(502, "hub refused the certificate: " + result?.message)
        if (!isStored(pair.certificate)) return reply(502, "hub reported success but did not store the certificate")

        runIn(3, "rebootHub")
        return reply(202, "saved, rebooting")
    } catch (e) {
        return reply(500, "install failed: " + e.message)
    }
}

def rebootHub() {
    httpPostJson([uri: HUB, path: "/hub/reboot", timeout: 30, textParser: true,
                  body: [rebuildDatabase: false, purgeLogs: false]]) { }
}

private Map hubSettings() {
    Map hub = null
    httpGet([uri: HUB, path: "/hub/advanced/certificateJson", contentType: "application/json", timeout: 20]) { hub = it.data }
    return hub
}

private boolean isStored(String certificate) {
    return squash(hubSettings().certificate) == squash(certificate)
}

private String squash(String pem) {
    return (pem ?: "").replaceAll(/\s/, "")
}

private Map reply(Integer code, String message) {
    log.info "cert-push: " + code + " " + message
    return render(status: code, contentType: "application/json", data: JsonOutput.toJson([message: message]))
}
