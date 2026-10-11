# Macrion for VS Code

Edit a Macrion Advanced macro as ordinary local files, using VS Code’s Python ecosystem. This is the internal alpha desktop editing client; it does not execute macros on the computer or remotely press Play.

1. Install the supplied `.vsix` using **Extensions → … → Install from VSIX**. Install Microsoft’s **Python** and **Pylance** extensions for Python completion.
2. On the phone, open the macro editor’s **Python** tab, then **More → Connect computer**. Enable the connection and copy/share its pairing link. Both devices must be on a reachable LAN; wired Ethernet on the computer also works.
3. Run **Macrion: Pair or Reconnect Phone** in the VS Code command palette and paste the link. It expires after five minutes and is usable once. Close the phone editor before uploading changes.
4. Run **Macrion: Download Macro**. Choose a parent folder; the extension creates a new independent project folder and opens `program.py`.
5. Save your edits. Sync on Save is enabled by default and can be disabled in VS Code settings. **Macrion: Sync Saved Files to Phone** is also available. The status bar reports success, pending changes, or a conflict.

`program.py` is the saved Python. `resources.json` contains names, targets, settings declarations, and recorded gesture geometry. `images/` contains original image bytes. `.macrion/typings/` provides the Macrion API to Pylance; `.macrion/connection.json` stores identity and revision, without credentials. Keep the Macrion runtime import: `from macrion import macro`. Type hints describe the public API; they are not a desktop runtime emulator.

A recorded gesture appears as `macro.gesture("collect_reward")`; its geometry lives in `resources.json`. Normal inline gesture definitions remain supported.

The phone rejects uploads while its macro editor is open or when its saved revision has changed. Local work remains intact. Download a fresh copy into another folder to compare and merge; the extension does not silently overwrite either revision. Live chosen input values remain on the phone. Saved logic and resources apply on the next Play.

The connection uses HTTPS pinned to the certificate in the pairing link. Credentials are held in VS Code SecretStorage. The phone listens only during an explicitly enabled connection and exposes no run, delete, shell, or filesystem commands. **Disconnect** on the phone stops the listener; **Forget Phone** removes the computer’s local credential. One paired computer is remembered by this first version; new pairing replaces the previous credential.

A foreground notification keeps the editing service eligible to run in the background. This cannot guarantee connectivity during Android Doze or device-specific power management. Pending network failures retry while VS Code remains open. Wake the phone or re-enable its connection if necessary; discovery can locate the paired phone’s new port, and pasting a new link also reconnects. Client isolation/firewalls can prevent LAN access. There is no cloud relay, battery-exemption prompt, or permanent wake lock.

Build and verify through the repository’s deployment helper:

```
python3 scripts/deploy-debug.py --test-only --desktop-extension
```

This produces `tools/vscode-macrion/dist/macrion-0.1.0.vsix`; it does not publish to the Marketplace.
