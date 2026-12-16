# Cert Push

Lets a script replace the hub's HTTPS certificate, for example after a Let's Encrypt renewal. The script only needs this app's token, not the hub login.

## Install
1. **Apps Code → New App**, paste `apps/cert-push-app.groovy`, save.
2. In the editor's ⋮ menu choose **OAuth → Enable OAuth in App → Update**.
3. **Apps → Add user app → Cert Push**. Note the app id and token, then press **Done**.

## Use
```sh
jq -n --rawfile c fullchain.pem --rawfile k privkey.pem '{certificate: $c, privateKey: $k}' |
  curl -sS --fail-with-body -H "Authorization: Bearer $TOKEN" -H "Content-Type: application/json" \
    --data-binary @- "https://HUB/apps/api/APP_ID/install"
```

| Endpoint | Effect |
|---|---|
| `POST install` | Saves the pair, reads it back, then **reboots the hub** (it loads a certificate only at boot) |
| `GET status` | Read-only check that the app can reach the hub's settings |

| Reply | Meaning |
|---|---|
| 202 | Saved, rebooting |
| 400 | Certificate or key missing |
| 409 | This certificate is already stored; no reboot, so a bad certificate cannot cause a reboot loop |
| 502 | The hub refused or did not store the certificate |
| 500 | The hub's settings could not be read or changed |

## Limits
- It relies on the hub's own settings pages at `127.0.0.1:8080`, which are not an official API. Tested on 2.5.3.152.
- Anyone with the token can replace the certificate and reboot the hub.
- Check your script against the hub's certificate before sending the key; `curl -k` would send it to anyone.
