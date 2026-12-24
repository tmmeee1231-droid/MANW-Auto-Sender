# MANW Safe Panel

This branch contains a separate, privacy-first static interface for MANW.

## Deploy
Create a Render Static Site from this branch:
- Branch: `safe-manw-panel`
- Publish directory: `safe-panel`
- Build command: leave empty (if the dashboard requires a value, use `echo "static site"`).

## Scope
- No camera, microphone, location, screen-sharing, accessibility, or remote-control APIs.
- The image picker creates a local browser preview only; it does not upload files.
- No passwords, tokens, or private keys are stored in this frontend.
- The original application on the default branch is untouched.

Device pairing and persistent storage are intentionally not implemented in this first safe UI release.
