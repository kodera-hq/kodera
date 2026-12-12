# Desktop changelog

## Unreleased

- Desktop signs in to workspace messages silently where supported and renews the same device before its session expires.
- Signing out clears the workspace offline. Desktop finishes signing out the device when the connection returns.
- Signing in and out works on devices without a system credential store. Desktop remembers when to retry a pending sign-out after a restart.
- On Linux devices without a system credential store, Desktop also signs out of the account online when it can reach the sign-in service.
