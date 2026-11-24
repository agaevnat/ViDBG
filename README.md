<h1 align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="src/main/resources/META-INF/pluginIcon_dark.svg">
    <img src="src/main/resources/META-INF/pluginIcon.svg" width="80" alt="">
  </picture><br>
  ViDBG
</h1>

<p align="center">
  <b>See your program's state as a picture while you debug.</b><br>
  Variables are cards, references are arrows — in every JetBrains IDE with a debugger.
</p>

<!-- Marketplace badges go here once the plugin is published, e.g.:
<p align="center">
  <a href="https://plugins.jetbrains.com/plugin/XXXXX-vidbg"><img src="https://img.shields.io/jetbrains/plugin/v/XXXXX.svg" alt="Version"></a>
  <a href="https://plugins.jetbrains.com/plugin/XXXXX-vidbg"><img src="https://img.shields.io/jetbrains/plugin/d/XXXXX.svg" alt="Downloads"></a>
</p>
-->

<p align="center">
  <img src="docs/images/overview.png" alt="ViDBG: variables and the objects they reach, as cards and arrows" width="900">
</p>

> **Alpha.** ViDBG works, but it's young: if something looks wrong, please
> [report it](#reporting-problems) — it takes one click.

## Features

### Cards and arrows

Every variable is a card: its name, type, value, and where it lives. A pointer or reference is an arrow to the
card of the object it leads to — one card per object, however many arrows point at it, so shared objects,
aliases and cycles are plain to see.

<p align="center"><img src="docs/images/cards-and-arrows.png" alt="Cards and arrows" width="800"></p>

### The pool: put on the canvas only what matters

All variables of the current frame wait in the pool on the left. Drag the ones you care about onto the canvas —
or double-click them — and they stay there as you step, in that function, until you drag them back. Only
what's on the canvas is read past its own value: even a huge program stays fast.

<p align="center"><img src="docs/images/pool.gif" alt="Dragging variables between the pool and the canvas" width="800"></p>

### Expand objects, follow pointers

Expand a card to see its fields or elements; follow a pointer as deep as you like — a linked list a card at a
time. Arrays of plain values pack into a grid. Internals (Python's special variables, a JavaScript object's
prototype, .NET reflection objects) stay folded until you ask for them.

<p align="center"><img src="docs/images/expand.png" alt="Expanded cards" width="800"></p>

### What changed

After each step, cards and fields that changed are marked; variables gone out of scope fade out.

<p align="center"><img src="docs/images/changes.png" alt="Change markers" width="800"></p>

### Globals and statics stand out

Global variables are tinted red, static fields yellow — and so is every object they hold, wherever it shows up.

<p align="center"><img src="docs/images/globals.png" alt="Globals and statics" width="800"></p>

### Threads, frames and deadlocks

Pick any suspended thread and any frame of its stack; the IDE's editor follows. Threads stuck in a deadlock are
flagged, with the cycle that holds them.

<p align="center"><img src="docs/images/threads.png" alt="Threads, frames and deadlocks" width="800"></p>

### Watches

The IDE's watch expressions show up as cards too, updated as you add or change them.

<p align="center"><img src="docs/images/watches.png" alt="Watches as cards" width="800"></p>

### Search

Find any variable, object or field by name — a regular expression — on the canvas or in the pool
(<kbd>Ctrl</kbd>+<kbd>F</kbd> / <kbd>⌘</kbd>+<kbd>F</kbd>).

<p align="center"><img src="docs/images/search.png" alt="Search" width="800"></p>

## Supported IDEs

<p align="center">
  <a href="https://www.jetbrains.com/idea/" title="IntelliJ IDEA — Java, Kotlin"><img src="https://resources.jetbrains.com/storage/products/company/brand/logos/IntelliJ_IDEA_icon.svg" alt="IntelliJ IDEA" width="64"></a>&nbsp;&nbsp;
  <a href="https://www.jetbrains.com/clion/" title="CLion — C, C++"><img src="https://resources.jetbrains.com/storage/products/company/brand/logos/CLion_icon.svg" alt="CLion" width="64"></a>&nbsp;&nbsp;
  <a href="https://www.jetbrains.com/rust/" title="RustRover — Rust"><img src="https://resources.jetbrains.com/storage/products/company/brand/logos/RustRover_icon.svg" alt="RustRover" width="64"></a>&nbsp;&nbsp;
  <a href="https://www.jetbrains.com/go/" title="GoLand — Go"><img src="https://resources.jetbrains.com/storage/products/company/brand/logos/GoLand_icon.svg" alt="GoLand" width="64"></a>&nbsp;&nbsp;
  <a href="https://www.jetbrains.com/pycharm/" title="PyCharm — Python"><img src="https://resources.jetbrains.com/storage/products/company/brand/logos/PyCharm_icon.svg" alt="PyCharm" width="64"></a>&nbsp;&nbsp;
  <a href="https://www.jetbrains.com/phpstorm/" title="PhpStorm — PHP"><img src="https://resources.jetbrains.com/storage/products/company/brand/logos/PhpStorm_icon.svg" alt="PhpStorm" width="64"></a>&nbsp;&nbsp;
  <a href="https://www.jetbrains.com/ruby/" title="RubyMine — Ruby"><img src="https://resources.jetbrains.com/storage/products/company/brand/logos/RubyMine_icon.svg" alt="RubyMine" width="64"></a>&nbsp;&nbsp;
  <a href="https://www.jetbrains.com/rider/" title="Rider — C#, .NET"><img src="https://resources.jetbrains.com/storage/products/company/brand/logos/Rider_icon.svg" alt="Rider" width="64"></a>&nbsp;&nbsp;
  <a href="https://www.jetbrains.com/webstorm/" title="WebStorm — JavaScript, TypeScript"><img src="https://resources.jetbrains.com/storage/products/company/brand/logos/WebStorm_icon.svg" alt="WebStorm" width="64"></a>
</p>

Version 2026.2 or newer. Each IDE's own debugger does the work; ViDBG knows how each one tells two references
to the same object apart:

| Languages | Debugger | An object is known by |
|---|---|---|
| Java, Kotlin | JVM (JDI) | its object id |
| C, C++, Rust | GDB, LLDB | its address in memory |
| Go | Delve | its address in memory |
| Python | pydevd / DAP | `id()` |
| PHP | Xdebug | `spl_object_id()` |
| Ruby | ruby-debug-ide / debase | `object_id` |
| C#, .NET | Rider's debugger | its address in memory |
| JavaScript, TypeScript | V8 inspector | a number ViDBG gives it for the session |

Any other language with a debugger in a JetBrains IDE works too: cards and arrows all the same, but an object
reached two ways shows up as two cards — telling it's one object needs that knowledge.

## Getting started

1. Install: **Settings → Plugins → Marketplace**, search for **ViDBG**.
   Or download the latest release and use **Settings → Plugins → ⚙ → Install Plugin from Disk…**
2. Start debugging and stop at a breakpoint.
3. Open the **ViDBG** tool window (bottom), drag a variable from the pool onto the canvas.

Cards can be moved, selected (<kbd>Ctrl</kbd>/<kbd>⌘</kbd>+click for several) and expanded (chevron or
double-click). Drag empty space to pan, <kbd>Ctrl</kbd>/<kbd>⌘</kbd>+wheel to zoom.

## Known limitations

- **.NET:** the garbage collector may move an object between steps — it then shows up as a new card. Reading
  an object runs its property getters, as the IDE's own debugger view does.
- **C#:** no Globals section yet.
- **PHP:** objects reached from frames below the top are known by their path, not their id.
- **JavaScript:** numbering objects runs a tiny function in the debugged program (a `WeakMap` held by the
  debugger — nothing of the program's is touched or kept alive).
- A watch that is just a global's name is tinted like that global by name alone.

## Reporting problems

Use the GitHub button in the ViDBG tool window's title: it opens a new issue here, filled in with your IDE,
debugger and plugin version — nothing is sent until you submit it. If the plugin itself fails, the IDE's error
dialog offers **Report on GitHub**, with the stack trace filled in.

## Building from source

Requirements: JDK 25 and the JetBrains IDEs whose debuggers the adapters compile against, installed where
`build.gradle.kts` expects them (`D:/JetBrains/…` — change the paths at its top to yours).

```bash
./gradlew buildPlugin      # build/distributions/ViDBG-<version>.zip
./gradlew runIde           # IntelliJ IDEA sandbox with the plugin
./gradlew runCLion         # likewise: runGoLand, runPyCharm, runPhpStorm, runRider, runRubyMine, runRustRover, runWebStorm
./gradlew verifyPlugin     # IntelliJ Plugin Verifier, against the installed IDEs
```

## License

[MIT](LICENSE) © 2026 Natik Agaev

JetBrains product names and logos are trademarks of JetBrains s.r.o., shown here only to say which IDEs ViDBG
works in.
