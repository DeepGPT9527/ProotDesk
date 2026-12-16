# Native terminal · 0.0.1-beta

## Using the terminal

Start a container, open its terminal and select a shell installed in the image, such as `/bin/sh`. The native Compose view opens a real PTY session with `TERM=dumb` and an initial size of **24 rows × 80 columns**. It displays plain text and handles a subset of terminal control sequences. SGR styles are flattened. Full-screen applications such as `vim` and `top` may render incorrectly. Automatic PTY resizing is not guaranteed. The older xterm.js assets do not drive this view.

Use **Send** to submit the draft as a line with a trailing carriage return. Echo comes from the guest. **The input field is always visible, even when a program disables echo. Never type a password here.** To end a shell, use `exit` or close its session. Leaving the page does not stop the container. Use Logs → exec for non-interactive commands.

An acknowledgement confirms bytes written to the PTY. Check the shell output for the command result. On timeout, the effect is unknown and the app does not automatically resend input. Check the session and the affected data before deciding whether to retry. [MCP clients](MCP.md#terminal-and-file-limits) use separate tools to send input, read output and resize the PTY.

## Internal API

```
core pty-run <rows> <cols> -- <program> [args...]
```

Rows/cols are integers 1..1000. A fresh `/dev/ptmx` master is unlocked using TIOCSPTLCK and TIOCGPTN, and `/dev/pts/N` is opened as the slave. The child uses the slave for stdin/stdout/stderr and `Setsid`, `Setctty`, `Ctty=0`. This creates a real controlling terminal. The application starts a private exec session, never attaches to or signals the existing container main. When the program basename is `proot`, `--kill-on-exit` is inserted unless already present. The caller must use the trusted proot executable/arguments and its own validated container configuration.

Users type normal terminal text. Only the private Engine/Core transport uses JSONL. The Engine encodes text as UTF-8. The protocol can carry binary data and control characters.

stdin JSONL (one JSON object per line):

* `{"type":"input","requestId":1,"dataBase64":"bHMN"}` sends `ls` followed by carriage return. The Core accepts up to 256 KiB of decoded bytes per frame. The Android Engine limits a single submission to 65,536 UTF-8 bytes. `requestId` is an optional nonnegative integer on input only. The Engine uses a positive per-session ID. Omitting it or using zero retains the legacy behavior without acknowledgement.
* `{"type":"resize","rows":37,"cols":111}`: TIOCSWINSZ, foreground SIGWINCH via kernel, plus notification to private child leader. Frames are applied in input order.
* `{"type":"close"}`: close the private session.

Each JSONL line is bounded at 384 KiB. Unknown fields/types, malformed base64, multiple JSON objects, and invalid dimensions fail closed. The app should send small input chunks, not near-limit frames.

stdout JSONL only:

* `{"stage":"terminal","type":"ready","pid":123}` after successful child start.
* `{"stage":"terminal","type":"output","dataBase64":"..."}`: master bytes, preserving terminal escape sequences and control bytes in chunks of up to 16 KiB.
* `{"stage":"terminal","type":"input-accepted","requestId":1,"bytes":3}` confirms the completed PTY write for the matching positive ID. `bytes` counts decoded bytes. Output can interleave with acknowledgements. A client must tolerate output frames between `ready` and `exit`.
* `{"stage":"terminal","type":"error","message":"..."}` on transport/io/start/cleanup failure.
* `{"stage":"terminal","type":"exit","exitCode":0}` after cleanup, when the output transport remains writable. Signal termination reports `128 + signal`. Unreaped timeout reports -1 and error. If stdout is broken/backpressured until its deadline, CLI exits nonzero and closes transport rather than pretending it can emit a reliable final JSON line.

There is no generic `complete` event and no raw terminal bytes on stdout. Child stderr goes through the slave and appears as output. Core stderr has no progress stream. A nonzero child exit is represented in exitCode. A protocol/core failure also makes the CLI exit nonzero. Startup failure emits error without ready/exit.

## Lifecycle and safety

Ctrl-C (`0x03`) and Ctrl-D (`0x04`) are written to the master as plain bytes. The kernel TTY discipline decides what they mean. Resize never kills the container main. stdin EOF, explicit close, SIGTERM/SIGHUP/SIGINT, child exit, invalid frames, and output write failure close master/input, interrupt workers, and reap the private child. Shutdown sends HUP/TERM to the private child process group, then escalates to KILL after 500 ms with a 2 s reap bound. proot's kill-on-exit handles its traced descendants. Child natural exit permits a 200 ms output drain. stdout pipe writes use a 2 s deadline where supported.

### Android signal inheritance and Ctrl-C

On previously tested devices, Android app processes started with `SIGHUP`, `SIGINT` and `SIGQUIT` ignored (`/proc/self/status` `SigIgn` includes bits 0x1|0x2|0x4), and `execve` preserves `SIG_IGN` across exec. A POSIX shell that starts with a signal ignored may not restore it, so an interactive shell in a real PTY could ignore Ctrl-C. The tty still echoed `^C`, the kernel still sent SIGINT to the foreground group, but every member of the group ignored it. The foreground command kept running and the shell stayed blocked in wait instead of returning to its prompt. In an earlier native PTY test, `sleep 20` survived `^C`. After resetting the three signals to `SIG_DFL` before fork, `^C` interrupted it and the prompt returned.

Before `cmd.Start()`, `terminalRun` calls `terminalPrepareChildSignals()` to install a never-stopped `signal.Notify` handler for `SIGHUP/SIGINT/SIGQUIT`. A caught disposition is reset to `SIG_DFL` by `execve`, so the private child (and everything it execs, including `proot` and the guest shell) gets normal signal semantics again. `signal.Ignore` would still leave the child ignoring them, and `signal.Reset` would restore the inherited ignore, so neither is used. Regression test `TestTerminalChildSignalDefaultsFromIgnoredParent` runs a helper process that reproduces the inherited-ignore state and asserts the PTY child's `SigIgn` no longer contains those bits.

The shell decides how to interpret `0x04`. Android's `/system/bin/sh` (mksh) does not act on the tty EOF character inside its line editor in this PTY (it echoes `^D` and stays alive), while guest shells such as busybox `ash` usually exit. The app's own close path uses the `close` frame. The ARM test requests a clean shell exit with `exit`, not `^D`.

## Verification scope

Earlier 0.4 tests used Linux PTYs and a Termux ARM64 environment. Those results and binary hashes describe historical builds only. For a new build, run `go test -count=1 -run '^TestTerminal' ./...` from `core-go`. The tests select `PROOTDESK_TEST_SHELL` if configured, otherwise `/system/bin/sh` when available or `/bin/sh`.

Check the installed APK separately with disposable data. Verify shell interaction, input acknowledgements and timeout handling, output ordering across sessions, Ctrl-C, session close and process cleanup. Native PTY tests alone do not establish correct rendering, Android keyboard behavior or app lifecycle handling.
