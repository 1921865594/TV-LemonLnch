# Debug builds remain debuggable: preserve original symbols and skip bytecode
# optimizations, while R8 still removes unreachable classes/members and resources.
-dontobfuscate
-dontoptimize
