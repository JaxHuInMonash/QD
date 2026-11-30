package com.dreame.qd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.dreame.qd.config.ConfigValidator;
import com.dreame.qd.config.QdProperties;
import com.dreame.qd.integration.feishu.CommentInbox;
import com.dreame.qd.integration.feishu.CommentInbox.Pending;
import com.dreame.qd.integration.feishu.CompositeCommentInbox;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class CompositeInboxTests {
    static class Part implements CommentInbox {
        final List<Pending> items = new ArrayList<>();
        final List<String> cleared = new ArrayList<>();
        @Override public List<Pending> listPending() { return items; }
        @Override public void clear(String recordId) { cleared.add(recordId); }
    }

    @Test
    void mergesBothTablesAndClearsInTheRightOne() {
        Part all = new Part(), mine = new Part();
        all.items.add(new Pending("r1", "A-1", "甲", "全部任务里的评论"));
        mine.items.add(new Pending("r1", "A-2", "乙", "个人清单里的评论"));
        var inbox = new CompositeCommentInbox(List.of(all, mine));
        var list = inbox.listPending();
        assertEquals(2, list.size());
        assertEquals("A-1", list.get(0).key());
        assertEquals("A-2", list.get(1).key());
        inbox.clear(list.get(1).recordId());
        inbox.clear(list.get(0).recordId());
        assertEquals(List.of("r1"), mine.cleared);
        assertEquals(List.of("r1"), all.cleared);
    }

    @Test
    void rejectsRecordIdWithoutPrefix() {
        assertThrows(IllegalArgumentException.class, () -> new CompositeCommentInbox(List.of(new Part())).clear("r1"));
    }

    @Test
    void validatesRemindRetryAt() {
        QdProperties p = new QdProperties();
        p.getSchedule().setRemindRetryAt("明天下午");
        assertEquals(true, ConfigValidator.validate(p).stream().anyMatch(s -> s.contains("remind-retry-at")));
        p.getSchedule().setRemindRetryAt("2026-11-30T16:00");
        assertEquals(false, ConfigValidator.validate(p).stream().anyMatch(s -> s.contains("remind-retry-at")));
    }
}
