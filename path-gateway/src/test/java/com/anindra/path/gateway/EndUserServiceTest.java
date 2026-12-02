package com.anindra.path.gateway;

import com.anindra.path.api.ApiException;
import com.anindra.path.domain.UsageRecord;
import com.anindra.path.repo.BlockedEndUserRepository;
import com.anindra.path.repo.UsageRecordRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:endusertest;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=validate",
        "gateway.bootstrap-demo-key=false",
        "gateway.master-key-path=./target/test-master.key"
})
class EndUserServiceTest {

    @Autowired
    private EndUserService endUsers;

    @Autowired
    private UsageRecordRepository usage;

    @Autowired
    private BlockedEndUserRepository blocked;

    @BeforeEach
    void clean() {
        usage.deleteAll();
        blocked.deleteAll();
    }

    @Test
    void anEndUserIsListedWithItsSpendAndCanBeBlocked() {
        usage.save(record("alice", "0.25"));
        usage.save(record("alice", "0.10"));

        var rows = endUsers.list(10);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("end_user")).isEqualTo("alice");
        assertThat(rows.get(0).get("requests")).isEqualTo(2L);
        assertThat(rows.get(0).get("blocked")).isEqualTo(false);

        endUsers.block("alice", "abuse report", "test");
        assertThatThrownBy(() -> endUsers.assertAllowed("alice"))
                .isInstanceOf(ApiException.class)
                .hasFieldOrPropertyWithValue("code", "end_user_blocked");
        assertThat(endUsers.list(10).get(0).get("blocked")).isEqualTo(true);

        endUsers.unblock("alice", "test");
        endUsers.assertAllowed("alice");
    }

    private static UsageRecord record(String endUser, String cost) {
        UsageRecord record = new UsageRecord();
        record.setEndUser(endUser);
        record.setPublicModelId("gpt-4o-mini");
        record.setProviderSlug("openai");
        record.setCreatedAt(Instant.now());
        record.setTotalTokens(10);
        record.setCostUsd(new BigDecimal(cost));
        record.setStatus(UsageRecord.Status.SUCCESS);
        return record;
    }
}
