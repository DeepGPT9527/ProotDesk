# Terminal · 0.0.4

## Using the terminal

Sessions open in the native transcript. Use this view for shell commands and logs. The transcript preserves SGR foreground and background colors, bold and underline. It understands the basic and bright ANSI colors, indexed 256-color palettes and RGB values. It retains up to 2,000 lines or 128 Ki UTF-16 units, whichever limit it reaches first.

Tap the terminal icon beside the input guidance to open the bundled xterm.js 5.5 emulator in the same PTY. Input is disabled from initialization until the retained history finishes replaying. Then tap inside the terminal to type directly into the guest. Use this mode for screen addressing, alternate buffers and interactive programs such as `vim` and `top`. Back returns to the transcript. New sessions start at 24 rows by 80 columns and default to `TERM=xterm-256color` if the image does not provide `TERM`. The transcript estimates visible rows and columns. The full terminal uses the fit add-on to measure the actual grid after layout, rotation or keyboard changes.

The emulator loads six bundled HTML, CSS and JavaScript assets through an app-owned HTTPS origin. WebView returns a local error for other requests. It blocks file and content access, external navigation and new windows. On renderer failure the app returns to the transcript and reports the problem. Changing sessions or returning to the transcript discards the WebView and cancels queued keystrokes that have not started. A write already in progress may still arrive. Opening the emulator replays the retained PTY history with input disabled so old terminal queries cannot send replies to a running program. After a gap, the emulator resets its parser and displays a truncation marker. A truncated history may omit the original full-screen setup sequence.

The transcript sends a complete line with a trailing carriage return. Guest echo is the only displayed copy of the submitted line. The guest may change terminal echo and input modes as programs run.

### Protected password entry

Tap the lock beside the native input field for sensitive single-line input. It masks the field, requests the Android password keyboard, labels the field as a password to accessibility services and enables Android's secure-window flag while the protection is on. The protected field is separate from ordinary drafts and the clipboard recovery actions. Submitting, changing sessions or leaving protected mode clears the field. It never enters Android saved state. A confirmed write returns to normal line entry.

While the session stays connected, the status of a protected submission survives screen recreation. The receipt stores only the status, never the submitted text. A refusal means nothing was written. If the result is unknown, check the prompt before typing again. The app does not replay the line.

A protected line shares the same ordered queue with other input. Immediately before writing, the Core checks its current line discipline. It accepts protected input only when canonical mode is on, echo is off, and carriage return is configured to finish the line. If those conditions are not met, the PTY refuses the line without writing any bytes and stays open. Protected lines are limited to 4095 UTF-8 bytes plus the final carriage return and cannot contain control characters. This protects ordinary password prompts that use canonical input with echo disabled. It cannot guarantee protection from a malicious guest or host, other applications with privileged access, accessibility services, memory inspection or compromised system software. Protected line entry is unavailable in interactive xterm mode.

Checking terminal settings and writing the line are separate operations. The guest can change its settings between them or print the input itself. Only use protected entry with a trusted program at a known password prompt.

The full terminal surface uses a dark background regardless of the rest of the app's light/dark theme. PTY and rendering buffers remain bounded. An output gap resets the local VT parser/emulator context and is called out in the transcript.

## Input and recovery

ProotDesk asks the keyboard to disable autocorrection and capitalization. Finish selecting a candidate before sending composed text. Hardware Enter and the on-screen Enter key submit a nonempty draft. With no ordinary draft they send a carriage return. Protected entry requires a nonempty line. The IME Send button submits a nonempty draft only. While waiting for a receipt, you can type the next line. Enter stays blocked until the receipt arrives or fails.

With a native line draft, Left, Right, Home and End move the local cursor. Otherwise they go to the PTY. Up, Down, Tab, Esc and Ctrl-C/D/L are shell controls. In the transcript, Ctrl-C with selected text keeps its usual copy behavior. Symbol keys insert at the cursor or replace the selection. In full terminal mode, shortcuts and symbols go directly to xterm and leave the transcript draft unchanged.

Each session has a separate input queue, draft and output offset. **Resume reading output** retries from the last accepted offset and never reruns input. If a session ends, check the exit code or reported error and switch sessions or start a new one. For ordinary line input, a failed acknowledgement restores the line unless you have started editing another draft. Use **Copy draft** or **Copy unconfirmed line** to recover text manually while it is available. These actions copy plain text to the Android clipboard. Verify the effect of the earlier input before reusing it. Protected lines and full-terminal keystrokes cannot be recovered this way. Drafts are memory-only and do not survive engine shutdown, history eviction or process death.

When you close a session or stop its container, ProotDesk allows up to one second for the reader to finish processing output and the exit event after the wrapper stops. This prevents Android from interrupting a pending read during normal cleanup. Cleanup still has a deadline. A protocol failure can leave the session in `ERROR` even if the child exited with code 0.

[TerminalInteractionTest](../android-app/app/src/test/java/dev/prootdesk/TerminalInteractionTest.kt) covers physical keys, independent queues, cancellation and recovery of an unconfirmed line alongside newer edits. [BasicTerminalBufferTest](../android-app/app/src/test/java/dev/prootdesk/BasicTerminalBufferTest.kt) checks exact ARGB values at every input split. Run `node --test android-app/app/src/test/js/terminal.test.cjs` on the build host for emulator protocol tests using a mock xterm. Check real keyboard composition, rotation, clipboard behavior and session interruption separately on a disposable container. Device results are tracked in [the acceptance checklist](TODO-ROUND4.md).

## Internal API

```
core pty-run <rows> <cols> -- <program> [args...]
```

Rows/cols are integers 1..1000. A fresh `/dev/ptmx` master is unlocked using TIOCSPTLCK and TIOCGPTN, and `/dev/pts/N` is opened as the slave. The child uses the slave for stdin/stdout/stderr and `Setsid`, `Setctty`, `Ctty=0`. This creates a real controlling terminal. The application starts a private exec session, never attaches to or signals the existing container main. When the program basename is `proot`, `--kill-on-exit` is inserted unless already present. The caller must use the trusted proot executable/arguments and its own validated container configuration.

Users type normal terminal text. Only the private Engine/Core transport uses JSONL. The Engine encodes text as UTF-8. The protocol can carry binary data and control characters.

stdin JSONL (one JSON object per line):

* `{"type":"input","requestId":1,"dataBase64":"bHMN"}` sends `ls` followed by carriage return. The Core accepts up to 256 KiB of decoded bytes per frame. The Android Engine limits a single submission to 65,536 UTF-8 bytes. `requestId` is an optional nonnegative integer on ordinary input only. The Engine uses a positive per-session ID. Omitting it or using zero retains the legacy behavior without acknowledgement.
* `{"type":"protected-input","requestId":2,"dataBase64":"c2VjcmV0DQ=="}` is reserved for protected native line entry. The Core requires a positive request ID, one valid UTF-8 line without control characters followed by carriage return, and verifies canonical/no-echo/carriage-return termios immediately before the write. It clears its temporary byte slice after the check/write. It returns either the regular `input-accepted` receipt or `input-refused` with zero accepted bytes. Refusal does not terminate or replay the session. MCP tools cannot call this private PTY frame.
* `{"type":"resize","rows":37,"cols":111}`: TIOCSWINSZ, foreground SIGWINCH via kernel, plus notification to private child leader. Frames are applied in input order.
* `{"type":"close"}`: close the private session.

Each JSONL line is bounded at 384 KiB. Unknown fields/types, malformed base64, multiple JSON objects, and invalid dimensions fail closed. The app should send small input chunks, not near-limit frames.

stdout JSONL only:

* `{"stage":"terminal","type":"ready","pid":123}` after successful child start.
* `{"stage":"terminal","type":"output","dataBase64":"..."}`: master bytes, preserving terminal escape sequences and control bytes in chunks of up to 16 KiB.
* `{"stage":"terminal","type":"input-refused","requestId":2,"bytes":0}` indicates a protected line was rejected before any bytes were written. The session remains available for normal input.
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

The [round 14 device checks](ROUND14-REPORT.md) covered session cleanup on the 0.0.2 development APK. Verify color palettes, full-screen programs, soft and physical keyboards, PTY resize, back navigation and protected input on the current beta package and then on the signed release. Verify shell interaction, input acknowledgements and timeout handling, output ordering across sessions, Ctrl-C, session close and process cleanup. Native PTY tests alone do not establish correct rendering, Android keyboard behavior or app lifecycle handling.
