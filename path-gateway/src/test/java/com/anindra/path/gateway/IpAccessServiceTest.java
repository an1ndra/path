package com.anindra.path.gateway;

import com.anindra.path.admin.AuditService;
import com.anindra.path.api.ApiException;
import com.anindra.path.domain.IpRule;
import com.anindra.path.repo.IpObservationRepository;
import com.anindra.path.repo.IpRuleRepository;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.net.InetAddress;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

class IpAccessServiceTest {

    private final IpRuleRepository rules = Mockito.mock(IpRuleRepository.class);
    private final IpObservationRepository observations = Mockito.mock(IpObservationRepository.class);
    private final IpAccessService service = new IpAccessService(
            rules, Mockito.mock(com.anindra.path.admin.DeletedRecordService.class),
            observations, Mockito.mock(AuditService.class));

    private static IpRule rule(String cidr, String scope, String action, Instant expires) {
        IpRule rule = new IpRule();
        rule.setCidr(cidr);
        rule.setScope(scope);
        rule.setAction(action);
        rule.setEnabled(true);
        rule.setExpiresAt(expires);
        return rule;
    }

    @Test
    void aDenyRuleBlocksAMatchingAddress() {
        when(rules.findByEnabledTrue()).thenReturn(List.of(rule("203.0.113.0/24", "all", "deny", null)));

        IpAccessService.Decision decision = service.check("203.0.113.9", "api");

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.code()).isEqualTo("ip_blocked");
    }

    @Test
    void anAllowRuleTurnsItsScopeIntoAnAllowlist() {
        when(rules.findByEnabledTrue()).thenReturn(List.of(rule("10.0.0.0/8", "api", "allow", null)));

        assertThat(service.check("10.2.3.4", "api").allowed()).isTrue();
        IpAccessService.Decision outside = service.check("203.0.113.9", "api");
        assertThat(outside.allowed()).isFalse();
        assertThat(outside.code()).isEqualTo("ip_not_allowed");
    }

    @Test
    void theAllowlistDoesNotLeakAcrossScopes() {
        when(rules.findByEnabledTrue()).thenReturn(List.of(rule("10.0.0.0/8", "admin", "allow", null)));

        assertThat(service.check("203.0.113.9", "api").allowed()).isTrue();
        assertThat(service.check("203.0.113.9", "admin").allowed()).isFalse();
    }

    @Test
    void denyWinsWhenAllowAndDenyBothMatch() {
        when(rules.findByEnabledTrue()).thenReturn(List.of(
                rule("10.0.0.0/8", "all", "allow", null),
                rule("10.1.0.0/16", "all", "deny", null)));

        assertThat(service.check("10.1.2.3", "api").allowed()).isFalse();
        assertThat(service.check("10.2.3.4", "api").allowed()).isTrue();
    }

    @Test
    void anExpiredRuleIsIgnored() {
        when(rules.findByEnabledTrue()).thenReturn(List.of(
                rule("203.0.113.0/24", "api", "deny", Instant.now().minusSeconds(60))));

        assertThat(service.check("203.0.113.9", "api").allowed()).isTrue();
    }

    @Test
    void cidrMatchingHandlesV4AndV6() throws Exception {
        IpAccessService.Cidr v4 = IpAccessService.Cidr.parse("203.0.113.0/24");
        assertThat(v4.contains(InetAddress.getByName("203.0.113.9"))).isTrue();
        assertThat(v4.contains(InetAddress.getByName("203.0.114.9"))).isFalse();

        IpAccessService.Cidr v6 = IpAccessService.Cidr.parse("2001:db8::/32");
        assertThat(v6.contains(InetAddress.getByName("2001:db8::1"))).isTrue();
        assertThat(v6.contains(InetAddress.getByName("2001:db9::1"))).isFalse();
    }

    @Test
    void aPrefixOfZeroIsRejected() {
        assertThatThrownBy(() -> IpAccessService.Cidr.parse("0.0.0.0/0"))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> IpAccessService.Cidr.parse("::/0"))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void observationsAreThrottledByWritesNotByRequests() {
        when(observations.findById("198.51.100.7")).thenReturn(java.util.Optional.empty());

        service.observe("198.51.100.7", "api", "IN", "test");
        service.observe("198.51.100.7", "api", "IN", "test");

        Mockito.verify(observations, Mockito.times(1)).save(Mockito.any());
    }

    @Test
    void createRejectsAnUnknownScopeOrAction() {
        assertThatThrownBy(() -> service.createRule("10.0.0.0/8", "nope", "deny", null, null, "test"))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.createRule("10.0.0.0/8", "api", "nope", null, null, "test"))
                .isInstanceOf(ApiException.class);
    }
}
