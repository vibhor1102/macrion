# Macrion for VS Code

> Dedicated computer/IDE integration is deferred. This directory retains the
> prototype for possible later reuse; the connection entry is hidden from the
> current phone editor. Use the phone Python editor directly or through scrcpy.
> See [Advanced Python authoring](../../docs/development/advanced-python.md).
> The shared `typings/` definitions remain in active use by the phone editor.

## Retained prototype workflow

Edit an Advanced macro as ordinary local files using VS Code’s Python ecosystem. This internal alpha client does not execute macros on the computer or remotely press Play.

1. Install the supplied `.vsix` through **Extensions → … → Install from VSIX**. Install Microsoft’s **Python** and **Pylance** extensions for Python completion.
2. Leave VS Code open. The extension advertises this window automatically. Both devices must share a reachable LAN; wired Ethernet on the computer works too.
3. On the phone, open **Python → More → Connect computer**, select the VS Code window, and click **Accept** in its notification. No copied link or code is needed. Rejecting, dismissing, or letting the invitation expire grants no access.
4. Pairing reveals the **Macrion sidebar** and its list of Advanced macros. Nothing is downloaded or uploaded until you select a macro.
5. Click a macro to download it on first use and open it as the current VS Code folder, with `program.py` ready to edit. Reopening uses the same folder. Opening replaces the current workspace in that window; save unrelated work first.

Managed folders live beneath `~/.Macrion/<phone identity>/<macro name and identity>`. Windows uses the user's home directory too. There is no folder picker. Connection and type-hint metadata are hidden in the default Explorer presentation. The folder is ordinary local storage: you may initialize Git yourself, rename it within its phone directory, or add notes and IDE settings. Macrion never initializes Git, transfers `.git`, or overwrites unrelated files. Moving it out of the managed directory stops the sidebar finding it; opening that folder manually still allows synchronization.

`program.py` is the saved Python. `resources.json` contains names, targets, settings declarations and recorded gesture geometry. `images/` contains the declared image assets. `.macrion/typings/` provides API hints to Pylance, including `__builtins__.pyi` to describe the automatically available `macro` object. No import is required; explicit `from macrion import macro` remains supported. The extension refreshes its type definitions when opening a managed folder, including offline, without changing authored source or sync revisions. These hints do not execute macros on the computer. `.macrion/connection.json` holds identity, revision and the last synchronized content hash, without credentials. Recorded gestures can use `macro.gesture("collect_reward")`; inline definitions remain supported.

## Live editing

| Change | Behavior while connected |
| --- | --- |
| Save Python, resources or images in VS Code | Upload automatically after a short debounce. Sync on Save is enabled by default; disable it in VS Code settings if desired. |
| Save on the phone | The open macro folder checks for newer saved versions every 15 seconds. A clean folder updates automatically. The sidebar Refresh command checks immediately. |
| Unsaved text on either device | Stays on that device. Computer drafts block replacing the local macro files. Phone drafts are not exposed to the computer. |
| Phone editor remains open during a computer upload | Wait and retry once it closes. No phone draft is overwritten. |
| Both devices have changed since their last sync | Keep both versions and report a conflict. No automatic merge or overwrite. Compare/reconcile the content yourself in this alpha. |
| A macro is already running | Saved program/asset changes apply on the next Play. The current run keeps its fixed version. |

Only opened macro folders are synchronized; listing other macros does not download them. Git and unrelated files do not trigger transfers. Saving an unrelated file does not require saving macro drafts. A downloaded phone change is not echoed back as another upload. Chosen live input values stay on the phone. The sidebar reports connection, synchronization and conflict states; **Sync Saved Files to Phone** is available through its menu or the Command Palette.

Macrion's shared Python definitions supply API signatures and documentation without an import. In a quoted first argument (or its named equivalent), `macro.detect_image`, `detect_color`, `detect_text`, `detect_number`, `gesture` and `setting` suggest this macro's matching resources. Suggestions display their friendly names and insert stable keys, so renaming a resource does not break a reference. Filter by name or key; use **Ctrl+Space** to request suggestions again. They work offline using local resources, including an open valid `resources.json` draft. Comments, ordinary strings, dynamic expressions and unrelated Python projects receive no Macrion resource suggestions. The phone editor uses the same resource-argument definitions and provides compact, expandable function help.

## Pairing and reconnecting

Pairing remembers trust; connecting means the two services can currently reach each other. They are separate.

| Event | What the user needs to do |
| --- | --- |
| Close the editor, unload a macro, press Home or switch apps | Nothing ordinarily. The separate foreground connection service can stay active. |
| Reload/restart VS Code with the same profile | Pairing survives. The extension reconnects automatically when the phone service is reachable. |
| Press Disconnect on the phone, reboot, force-stop, or Android kills the service | Open Connect computer to enable the service again. Remembered credentials allow automatic reconnection without another Accept. |
| Network changes or temporarily sleeps | Pairing survives. The extension attempts discovery of the remembered phone and retries pending transport failures. Wake/re-enable the phone service if needed. |
| Forget Phone, erase either device's stored credentials, replace its certificate, or pair another computer | Select and accept again. This alpha stores one computer credential on the phone; accepting another replaces it. |

Closing the app UI is different from force-stopping it. Android Doze and manufacturer power management can interrupt even a foreground service; this is not a reason to discard pairing. The service is not automatically restarted after process death. There is no permanent wake lock, cloud relay or battery-exemption prompt. Connection-loss recovery and conflict tools remain alpha limitations.

Discovery uses DNS-SD/mDNS (Android NSD and Bonjour), with `_macrion-code._tcp` for VS Code windows. The phone searches while its connection screen is open. Both directions use HTTPS with pinned certificates. Selecting a computer sends an encrypted, short-lived invitation; accepting claims it once and obtains the phone credential. Desktop certificate keys and credentials live in VS Code SecretStorage. The phone exposes no run, delete, shell or arbitrary filesystem commands.

No root certificate installation or global TLS/proxy-setting changes are needed. Direct HTTPS requests use the client's own certificate-pinning Agent, which VS Code's request wrapper cannot replace. Certificate mismatch sends no invitation, credential or macro content. LAN isolation/firewalls can block discovery or access; use Search again after fixing network access.

Build and verify through the repository helper:

```
python3 scripts/deploy-debug.py --test-only --desktop-extension
```

This produces `tools/vscode-macrion/dist/macrion-0.1.0.vsix`; it does not publish to the Marketplace.
