# Database Migration Tester 0.2.1 (reconstructed source)\n\n# V0.2.1 reconstructed source snapshot

**Status: reconstructed, not original source. Not certified as source-equivalent to the V0.2.1 binary.**

This project was assembled from:
1. The available V0.2.0 source archive as the Java/backend baseline.
2. Exact frontend and font resources extracted from the supplied V0.2.1 JAR.
3. Original V0.2.1 application `.class` files retained under `recovery-reference/original-jar-classes/` for future decompilation/comparison.

The V0.2.1 JAR contains application classes `App`, `Bridge`, `Engine`, `Reports`, and `Tasks`, but no Java source files. The current environment did not have a Java decompiler available and outbound download was unavailable. Therefore backend changes between V0.2.0 and V0.2.1 have **not** been reconstructed from bytecode yet. Do not assume the Java source in `src/main/java` exactly matches the V0.2.1 binary.

## Build verification
The Java sources in this snapshot compile with the available JDK 21 using `-source 8 -target 8` and the bundled libraries. This verifies compilation only; it does not establish runtime equivalence with the supplied V0.2.1 JAR or Java 8 compatibility.

## Next verification
- Decompile the original app classes with CFR/FernFlower/Procyon.
- Compare decompiled methods with `src/main/java`.
- Port verified V0.2.1 backend changes.
- Build using an actual JDK 8 and run regression tests.
