# VeloGram clones

VeloGram 2..6 are clone flavors of velo40 (2026-12-19): own applicationId
(com.velogram.nagram100.c2..c6), launcher label, MCP port 9012..9016
(main: 9010). They install beside the main app with separate data.

Clone variants build only while verName contains "velo40"
(TMessagesProj/build.gradle, buildClones). The next main release builds
the main app alone. To rebuild clones, widen that condition.
