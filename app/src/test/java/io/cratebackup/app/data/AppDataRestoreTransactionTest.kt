package io.cratebackup.app.data

import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 验证应用数据恢复事务在准备阶段中断时仍能被 journal 发现并安全清理，
 * 防止暂存目录或新建的外置目标目录遗留后使后续恢复永久失败。
 */
class AppDataRestoreTransactionTest {

    /**
     * 为脚本生成提供隔离的恢复源目录。测试只检查命令，不执行 Root 操作。
     */
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    /**
     * 验证身份通过同目录临时文件原子发布，且目录创建和转移属主前已有恢复标记。
     * 防止 Shell 在中断时留下被误认为已发布的空身份记录。
     */
    @Test
    fun preparationMarkersMakeInterruptedDirectoryCreationRecoverable() {
        val source = temporaryFolder.newFolder("source")
        val script = AppDataRestoreTransaction(
            shell = RootShellHelper(),
            userId = 0,
            packageName = "com.example.target"
        ).standalone(mapOf("media" to source))

        val preparingMarker = script.indexOf("record_identity '%d:%i' \"${'$'}parent\" \"${'$'}mark.preparing\"")
        val stageCreation = script.indexOf("mkdir -m 700 \"${'$'}slot\" && chmod 700 \"${'$'}slot\" || exit 40")
        val stageIdentity = script.indexOf("record_identity '%d:%i:%u:%g' \"${'$'}slot\" \"${'$'}mark.slot\"")
        assertTrue(preparingMarker >= 0 && stageCreation > preparingMarker && stageIdentity > stageCreation)

        val createdMarker = script.indexOf("touch \"${'$'}mark.created\" || exit 40")
        val targetCreation = script.indexOf("mkdir -m 700 \"${'$'}dst\" || exit 42")
        val createdIdentity = script.indexOf("record_identity '%d:%i' \"${'$'}dst\" \"${'$'}mark.created_id\"")
        val assignOwner = script.indexOf("chown \"${'$'}appuid:${'$'}gid\" \"${'$'}dst\"")
        assertTrue(createdMarker >= 0 && targetCreation > createdMarker)
        assertTrue(createdIdentity > targetCreation && assignOwner > createdIdentity)
        assertTrue(script.contains("mv -- \"${'$'}3.tmp\" \"${'$'}3\" || exit 40"))
    }

    /**
     * 验证恢复在确认父目录后才清理缺少身份的空暂存目录。防止外置卷暂不可见时丢失日志，
     * 或在暂存目录身份未建立时递归删除未确认的内容。
     */
    @Test
    fun recoveryChecksParentAndOnlyRemovesEmptyStageWithoutIdentity() {
        val source = temporaryFolder.newFolder("source")
        val script = AppDataRestoreTransaction(
            shell = RootShellHelper(),
            userId = 0,
            packageName = "com.example.target"
        ).standalone(mapOf("media" to source))

        val parentIdentityCheck = script.indexOf("= \"${'$'}(cat \"${'$'}mark.preparing\")\" ] || exit 42")
        val interruptedCleanup = script.indexOf(
            "if [ -f \"${'$'}mark.preparing\" ] && [ ! -s \"${'$'}mark.slot\" ]; then"
        )
        val stageCleanup = script.indexOf("rmdir \"${'$'}slot\" || exit 40", interruptedCleanup)
        assertTrue(parentIdentityCheck >= 0 && interruptedCleanup > parentIdentityCheck && stageCleanup > interruptedCleanup)

        assertTrue(
            script.contains(
                "[ -f \"${'$'}journal/${'$'}key.slot\" ] || " +
                    "[ -f \"${'$'}journal/${'$'}key.preparing\" ] || continue"
            )
        )
    }
}
