# Hubitat apps

My apps and drivers for the [Hubitat Elevation](https://hubitat.com) hub. Each folder is one project.

| Project | What it does | Code |
|---|---|---|
| [lifx](lifx/README.md) | Local control of LIFX bulbs over the LAN | app, driver, library |
| [yeelight](yeelight/README.md) | Local control of Yeelight bulbs over the LAN | app, driver |
| [contact-notifier](contact-notifier/README.md) | Scheduled check of doors and locks, sent as one message | parent and child app |
| [cert-push](cert-push/README.md) | Installs the hub's HTTPS certificate from a script | app |

## Installing
Each project's README has its steps. In general, libraries and drivers go in before apps: open **Drivers Code**, **Libraries Code** or **Apps Code**, create a new entry and paste the file. The hub keeps its own copy, so paste again after a change here.

## History
`lifx`, `yeelight` and `contact-notifier` were imported with their commits from `lifx-hubitat`, `hubitat-yeelight` and `hubitat-contact-notifier`.
