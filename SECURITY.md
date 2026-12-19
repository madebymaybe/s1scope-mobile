# Security policy

S1Scope Mobile is a community beta. The scooter's LAN API uses plain HTTP on
port `8765` on a trusted local network; never expose it to the internet. The
relay uses TLS and authenticated device streams, but payload-level end-to-end
encryption is not implemented yet. See the
[user guide](https://madebymaybe.github.io/ola-ha-companion/) and
[FAQ](https://madebymaybe.github.io/ola-ha-companion/faq#privacy-and-safety)
for current limits.

Keep API keys, pairing codes, backup files, relay private keys, and release
keys private. Do not paste them into public issues or logs.

## Reporting a vulnerability

Please report security problems privately through GitHub's private vulnerability
reporting:

https://github.com/madebymaybe/s1scope-mobile/security/advisories/new

Do not open a public issue with exploit details or sensitive data. For
non-security bugs, use the [issue tracker](https://github.com/madebymaybe/s1scope-mobile/issues).
