# Keep readable stack traces for diagnostics
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# PairSync data/protocol classes
-keep class com.pairsync.audio.net.PairSyncProtocol$* { *; }
