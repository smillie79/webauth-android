# Security policy

## Reporting a vulnerability

Report security issues **privately** to **admin@webauth.com.au**.

You can also use the public contact details in:

- [Vulnerability disclosure policy](https://webauth.com.au/security/vdp.html)
- [security.txt](https://webauth.com.au/.well-known/security.txt)

Please include a clear description, affected version, and reproduction steps. Do not include live user secrets, credentials or production data, and do not open a public issue for a security report.

## Scope

This repository contains the Android client source for White Rabbit WebAuth. The vault, document-authentication and portal servers, production configuration, signing keys and Play credentials are separate and are not published here.

The public vulnerability disclosure policy explains scope, safe harbour and out-of-scope testing. Do not test any White Rabbit service without permission.

## Supported versions

The current Google Play production release is **1.13.1 (62)**. The `release/1.13.3` development branch targets **1.13.3 (64)** (consistency and recovery, unreleased); `main` remains 1.13.2 (63), also unreleased. Older builds are unsupported; the website's direct 1.9.3 APK is a legacy reference build and is blocked by the live vault API.
