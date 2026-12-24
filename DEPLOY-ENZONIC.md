# MANW Safe Build — Enzonic deployment

This branch is the safe hosted edition. It does not provide remote camera, microphone, screen capture, location tracking, accessibility input, or remote touch controls.

## Deploy on Enzonic (free plan)

1. Open https://deploy.enzonic.com and create/sign in to an account.
2. Create a new Node.js server app and connect GitHub repository `tmmeee1231-droid/MANW-Auto-Sender`.
3. Select branch `manw-free-hosting`.
4. Build command: `npm install`
5. Start command: `npm start`
6. Runtime: Node.js 22 or newer.
7. Add the environment variables below in the host's secret/environment settings. Never put secrets in GitHub files.
8. Deploy and open the generated HTTPS URL. Health check path: `/healthz`.

## Required environment variables

| Name | Value |
| --- | --- |
| `PERSISTENCE_API_URL` | `https://jxfddexgywjnivghndpj.supabase.co/functions/v1/manw-control-storage` |
| `PERSISTENCE_API_KEY` | The private MANW storage key supplied separately to the owner. Keep it secret. |
| `SUPABASE_ANON_KEY` | The Supabase publishable key supplied separately to the owner. |
| `INITIAL_ADMIN_PASSWORD` | Choose a new password of at least 16 characters. This is used only when the MANW state row is first initialized. |

Do not set `SUPABASE_SERVICE_ROLE_KEY` on this app. It remains inside the Supabase Edge Function.

## Persistence

Admin state, uploaded media, and the custom background are stored in Supabase, not on the host's local disk. The old Railway volume is not imported or modified by this branch.

## Free-plan limits

Enzonic's free Node.js hosting currently advertises 512 MB RAM, 1 GB storage, and a weekly keep-online check-in. Confirm the current limits in the Enzonic dashboard before relying on it for continuous availability. Apps may stop if the weekly check-in is missed.

## Safe functionality

- Admin login, logout, and password change
- Basic phone pairing and heartbeat/status
- Manual owner-initiated image/video uploads and gallery management
- Background image upload/reset
- Activity logs

Remote camera, microphone, screen, location, and touch/accessibility control endpoints are disabled.
