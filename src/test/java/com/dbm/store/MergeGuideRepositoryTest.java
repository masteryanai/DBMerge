package com.dbm.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.dbm.config.DbMergeProperties;
import com.dbm.domain.MergeGuide;

/**
 * 合并引导会话仓库的单元测试：保存/读取/列表排序/脚本落盘/删除与 id 校验。
 */
class MergeGuideRepositoryTest {

    @TempDir
    Path tempDir;

    private MergeGuideRepository repository;

    @BeforeEach
    void setUp() {
        DbMergeProperties properties = new DbMergeProperties();
        properties.setDataDir(tempDir.toString());
        repository = new MergeGuideRepository(new JsonStore(properties));
    }

    private MergeGuide guide(String id, Instant updatedAt) {
        return MergeGuide.builder()
                .id(id)
                .mode(MergeGuide.Mode.HISTORY)
                .stage(MergeGuide.Stage.STRUCTURE)
                .status("DRAFT")
                .createdAt(updatedAt.minusSeconds(60))
                .updatedAt(updatedAt)
                .baselineProfileName("scc_2")
                .targetProfileName("scc_merge_test")
                .build();
    }

    @Test
    @DisplayName("保存后可按 id 读取，列表按更新时间倒序")
    void saveAndList() {
        repository.save(guide("mg0000000001", Instant.parse("2026-11-03T01:00:00Z")));
        repository.save(guide("mg0000000002", Instant.parse("2026-11-03T02:00:00Z")));

        MergeGuide found = repository.findRequired("mg0000000001");
        assertEquals("scc_2", found.getBaselineProfileName());
        assertEquals(MergeGuide.Mode.HISTORY, found.getMode());

        List<MergeGuide> list = repository.list();
        assertEquals(2, list.size());
        assertEquals("mg0000000002", list.get(0).getId());
        assertEquals("mg0000000001", list.get(1).getId());
    }

    @Test
    @DisplayName("步骤脚本可写入并读取，删除后会话与目录都清理")
    void scriptsAndDelete() {
        repository.save(guide("mg0000000003", Instant.parse("2026-11-03T03:00:00Z")));
        repository.writeScript("mg0000000003", "structure.sql", "-- structure\nSELECT 1;\n");
        assertEquals("-- structure\nSELECT 1;\n", repository.readScript("mg0000000003", "structure.sql"));
        assertTrue(repository.scriptExists("mg0000000003", "structure.sql"));

        repository.delete("mg0000000003");
        assertTrue(repository.find("mg0000000003").isEmpty());
        assertFalse(repository.scriptExists("mg0000000003", "structure.sql"));
    }

    @Test
    @DisplayName("非法 id 与不存在的会话抛出明确异常")
    void invalidId() {
        assertThrows(IllegalArgumentException.class, () -> repository.findRequired("bad id!"));
        assertThrows(IllegalArgumentException.class, () -> repository.writeScript("../x", "structure.sql", "x"));
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> repository.findRequired("mg0000000099"));
        assertNotNull(missing.getMessage());
    }
}
