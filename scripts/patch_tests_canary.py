import io, os, sys

ROOT = r"D:\harness installed apps\parakeet-fr-workbench\android-app\app\src\test\java\com\yg\frenchasr\core"

p = os.path.join(ROOT, "ModelSpecsTest.kt")
s = io.open(p, encoding="utf-8").read()

old_canary = '''    @Test
    fun parakeetRequiresFourFiles() {
        val root = tmp.newFolder("models")
        val dir = File(root, ModelSpecs.PARAKEET.dirName).apply { mkdirs() }
        for (f in listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx")) File(dir, f).writeText("x")
        assertNull(ModelSpecs.PARAKEET.resolve(root))
        File(dir, "tokens.txt").writeText("x")
        assertNotNull(ModelSpecs.PARAKEET.resolve(root))
    }'''

new_canary = '''    @Test
    fun canaryRequiresThreeFiles() {
        val root = tmp.newFolder("models")
        val dir = File(root, ModelSpecs.CANARY.dirName).apply { mkdirs() }
        for (f in listOf("encoder.int8.onnx", "decoder.int8.onnx")) File(dir, f).writeText("x")
        assertNull(ModelSpecs.CANARY.resolve(root))
        File(dir, "tokens.txt").writeText("x")
        assertNotNull(ModelSpecs.CANARY.resolve(root))
    }'''

assert old_canary in s
s = s.replace(old_canary, new_canary)
s = s.replace('assertTrue(ModelSpecs.PARAKEET.sizeText().contains("465"))',
              'assertTrue(ModelSpecs.CANARY.sizeText().contains("147"))')

old_badge = '''        assertEquals("推荐 · 首选", ModelSpecs.PARAKEET.badge)
        assertEquals("法语最准", ModelSpecs.COHERE.badge)'''
new_badge = '''        assertEquals(listOf("最省", "锁语言", "480MB"), ModelSpecs.CANARY.tags)
        assertEquals(listOf("最准", "锁语言", "3.5GB"), ModelSpecs.COHERE.tags)
        // 收起状态那一行必须能独立看懂
        for (spec in ModelSpecs.all) {
            assertTrue("${spec.id} 摘要缺体积", spec.summaryText().contains("MB") || spec.summaryText().contains("GB"))
            assertTrue("${spec.id} 摘要缺语言", spec.summaryText().contains("语言") || spec.summaryText().contains("语种"))
            assertTrue("${spec.id} 缺标签", spec.tags.size >= 2)
        }'''
assert old_badge in s
s = s.replace(old_badge, new_badge)
io.open(p, "w", encoding="utf-8", newline="").write(s)
print("ModelSpecsTest PARAKEET left:", s.count("PARAKEET"))

p2 = os.path.join(ROOT, "LangPolicyTest.kt")
s2 = io.open(p2, encoding="utf-8").read()
old_q = '''    fun parakeetAndQwenNeverLock() {
        for (kind in listOf(ModelKind.PARAKEET, ModelKind.QWEN)) {'''
new_q = '''    fun qwenNeverLocks() {
        for (kind in listOf(ModelKind.QWEN)) {'''
assert old_q in s2
s2 = s2.replace(old_q, new_q)

anchor = '        assertEquals("auto", LangPolicy.badge(kind, true, "fr"))'
assert anchor in s2
s2 = s2.replace(anchor, anchor + '''
        // Canary 四语恒锁；不支持的语言回落到法语
        assertEquals("fr", LangPolicy.effective(ModelKind.CANARY, true, "fr").language)
        assertEquals("fr", LangPolicy.effective(ModelKind.CANARY, true, "zh").language)
        assertTrue(LangPolicy.effective(ModelKind.CANARY, true, "zh").note.contains("回落"))
        assertEquals(listOf("fr", "en", "es", "de"), LangPolicy.langsFor(ModelKind.CANARY))
        assertTrue(LangPolicy.quickFor(ModelKind.CANARY).contains("fr"))''')
io.open(p2, "w", encoding="utf-8", newline="").write(s2)
print("LangPolicyTest updated")
