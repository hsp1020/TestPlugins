package com.hsp1020.elevate

// Exact immutable Maven AAR member ranges and SHA-256 hashes, generated from the official archives.
// Only selected ARM64 files are downloaded; no remote code is loaded without hash verification.
internal object SpanQnnArtifacts {
    const val VERSION = "ort-1.30.0-qnn-2.53.0-ep-2.9.0"
    data class Source(val url: String, val bytes: Long)
    data class Entry(val name: String, val source: Source, val start: Long, val compressed: Long,
                     val bytes: Long, val method: Int, val sha256: String)
    private val ORT = Source("https://repo.maven.apache.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/1.30.0/onnxruntime-android-1.30.0.aar", 53040218L)
    private val EP = Source("https://repo.maven.apache.org/maven2/com/qualcomm/qti/onnxruntime-android-qnn/2.9.0/onnxruntime-android-qnn-2.9.0.aar", 1856669L)
    private val QNN = Source("https://repo.maven.apache.org/maven2/com/qualcomm/qti/qnn-runtime/2.53.0/qnn-runtime-2.53.0.aar", 84395958L)
    private val all = listOf(
        Entry("libonnxruntime.so", ORT, 340674L, 12408996L, 32990480L, 8, "df5d25c72a868dca773597c71e2000756d43fe4d70ade516d3693c54e12e0ada"),
        Entry("libonnxruntime_providers_qnn.so", EP, 1957L, 1854213L, 4918248L, 8, "d233b3c0953f5dd9a47749a215ebbe9718166d450144463c200158c10d379ed6"),
        Entry("libQnnHtp.so", QNN, 7151637L, 2042857L, 5124472L, 8, "327c4d8d0fde344f179e01a45d5f1a87ceb8b2781dc832ee40a16b00ad6354a3"),
        Entry("libQnnHtpPrepare.so", QNN, 9194557L, 36930808L, 91626448L, 8, "76c4c6aebd2a8b2d1b124c883204fec671eb3b8294a9efe95f47b60198a54757"),
        Entry("libQnnSystem.so", QNN, 82671573L, 1568465L, 4319464L, 8, "edb7a38e50fb1351aa45a21150bf7b21f04ee9ff1276d4e420c23d5462141de3"),
        Entry("libQnnHtpV69Stub.so", QNN, 55566183L, 296211L, 808520L, 8, "8da29c9ac8327c92d31e7d978918c4ea1f0cef073360de3d92d80860b8eb6fb1"),
        Entry("libQnnHtpV69Skel.so", QNN, 50987672L, 4578448L, 13981648L, 8, "c3ac6e69319c59da763b5b6d72016d051f40c743e4134fd7ca98ed27ad97305b"),
        Entry("libQnnHtpV73Stub.so", QNN, 60725058L, 298856L, 816224L, 8, "7398b503abec7f3d8b835cdb06787c8e253b7e6527ed1926d7a5bcd969ac27cb"),
        Entry("libQnnHtpV73Skel.so", QNN, 55862457L, 4862538L, 20852764L, 8, "ca2a2b232060b49d521db80ec76ab32bb8e3485975ae4e1858f6fc4bc3985e9c"),
        Entry("libQnnHtpV75Stub.so", QNN, 65899902L, 298857L, 816224L, 8, "843537f1c80c42beecc02df1102a80cd5e6be33cf72383d85035fd9127fbf771"),
        Entry("libQnnHtpV75Skel.so", QNN, 61023977L, 4875862L, 20832256L, 8, "5400214425fae9881fb1e482f9c237c2a354c228d72faf43331fd670b5decf6e"),
        Entry("libQnnHtpV79Stub.so", QNN, 71131032L, 298852L, 816224L, 8, "857c2ee1ffc341c92284a4247f0259b1a6179fd6cc62d680266368c49589ed7e"),
        Entry("libQnnHtpV79Skel.so", QNN, 66198822L, 4932147L, 20689620L, 8, "d367934aa9342ac617e2b7d835be60fd24c5742d8a33dca4e5405260577600d4"),
        Entry("libQnnHtpV81Stub.so", QNN, 76746233L, 308517L, 840848L, 8, "867dc9c397f974fa7d1d52d055d47bc9aaf6cf81ba0d6ba685d230c94323bb9e"),
        Entry("libQnnHtpV81Skel.so", QNN, 71429947L, 5316223L, 21864068L, 8, "a1e4523c02da0b8eb8e7052d10e1fd9821d4ab9a91e841ff3ed35624e5c2f449"),
        Entry("libQnnHtpV85Stub.so", QNN, 82343916L, 327598L, 890912L, 8, "8d9a454541062af84741c4e7091a7b85b0d0f9fda86bf6e5192350c421529190"),
        Entry("libQnnHtpV85Skel.so", QNN, 77054813L, 5289040L, 21768676L, 8, "ca168e61f3ed23197c027c74e02ea2514fb7cc1f0a65dbc44341de3c5faa21ae"),
        Entry("LICENSE.pdf", QNN, 84257656L, 136043L, 147577L, 8, "ec1dccfdcba5c6e64126e84199b8362bf4999107bfa567ebe831dbb4c461692b"),
        Entry("NOTICE.txt", QNN, 84240271L, 17316L, 130445L, 8, "0c5e8aad3506d0ab881cabaf0dae8de64e1784dc1ee6c873caf24a78fbf01924"),
    )
    fun forArch(arch: Int): List<Entry> = all.filter { !it.name.startsWith("libQnnHtpV") ||
        it.name.startsWith("libQnnHtpV${arch}Stub") || it.name.startsWith("libQnnHtpV${arch}Skel") }
}
