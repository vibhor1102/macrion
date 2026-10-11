# Macrion for VS Code

Edit a Macrion Advanced macro as ordinary local files, using VS Code’s Python ecosystem. This is the internal alpha desktop editing client; it does not execute macros on the computer or remotely press Play.

1. Install the supplied `.vsix` using **Extensions → … → Install from VSIX**. Install Microsoft’s **Python** and **Pylance** extensions for Python completion.
2. Leave VS Code open. The extension advertises this window automatically and shows a small **Macrion** indicator in the bottom status bar. Both devices must be on a reachable LAN; wired Ethernet on the computer also works.
3. On the phone, open **Python → More → Connect computer**, select the listed VS Code window, and click **Accept** in VS Code’s notification. There is no link or code to copy. **Reject**, closing the notification, or waiting one minute grants no access. Close the phone editor before uploading changes.
4. Run **Macrion: Download Macro**. Choose a parent folder; the extension creates a new independent project folder and opens `program.py`.
5. Save your edits. Sync on Save is enabled by default and can be disabled in VS Code settings. **Macrion: Sync Saved Files to Phone** is also available. The status bar reports success, pending changes, or a conflict.

`program.py` is the saved Python. `resources.json` contains names, targets, settings declarations, and recorded gesture geometry. `images/` contains original image bytes. `.macrion/typings/` provides the Macrion API to Pylance; `.macrion/connection.json` stores identity and revision, without credentials. Keep the Macrion runtime import: `from macrion import macro`. Type hints describe the public API; they are not a desktop runtime emulator.

A recorded gesture appears as `macro.gesture("collect_reward")`; its geometry lives in `resources.json`. Normal inline gesture definitions remain supported.

The phone rejects uploads while its macro editor is open or when its saved revision has changed. Local work remains intact. Download a fresh copy into another folder to compare and merge; the extension does not silently overwrite either revision. Live chosen input values remain on the phone. Saved logic and resources apply on the next Play.

Discovery uses DNS-SD/mDNS (Android NSD and Bonjour) with a distinct `_macrion-code._tcp` service for VS Code windows. The phone searches while its connection screen is open. Each direction uses HTTPS with a pinned certificate. Selecting a computer sends it an encrypted, short-lived invitation; accepting claims that invitation once and obtains the phone credential. Device names and discovery advertisements provide presence, with trust established by your selection and approval. Desktop certificate keys and phone credentials are held in VS Code SecretStorage. The phone listens only during an explicitly enabled connection and exposes no run, delete, shell, or filesystem commands. **Disconnect** on the phone stops the listener; **Forget Phone** removes the computer’s local credential. One paired computer is remembered by this first version; a newly accepted connection replaces the previous credential.

A foreground notification keeps the editing service eligible to run in the background. This cannot guarantee connectivity during Android Doze or device-specific power management. Pending network failures retry while VS Code remains open. Wake the phone or reopen its connection screen if necessary; discovery can locate the remembered phone’s new port. The status bar checks connectivity periodically and also shows sync/conflict states. Clicking it opens occasional connection commands; you do not need to click it to connect. Client isolation/firewalls can prevent mDNS discovery or LAN access; use **Search again** after fixing network access. There is no cloud relay, battery-exemption prompt, or permanent wake lock.

No root certificate installation or global TLS/proxy-setting changes are required. The
desktop client constructs its direct HTTPS request with its own certificate-pinning
Agent, so VS Code's request/proxy wrapper cannot replace that verification. The TLS
socket is released to the request only after its fingerprint matches the selected or
remembered phone; a mismatch sends no invitation, credential, or macro content.

Build and verify through the repository’s deployment helper:

```
python3 scripts/deploy-debug.py --test-only --desktop-extension
```

This produces `tools/vscode-macrion/dist/macrion-0.1.0.vsix`; it does not publish to the Marketplace.
