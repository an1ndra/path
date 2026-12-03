package com.anindra.path;

import com.anindra.path.gateway.ApiKeyService;
import com.anindra.path.repo.ClientKeyRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:keyiptest;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=validate",
        "gateway.bootstrap-demo-key=false",
        "gateway.master-key-path=./target/test-master.key"
})
@AutoConfigureMockMvc
class KeyIpAllowlistTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ApiKeyService apiKeys;

    @Autowired
    private ClientKeyRepository keys;

    private String plaintext;

    @BeforeEach
    void setUp() {
        keys.deleteAll();
        var created = apiKeys.create("ip-pinned", null, 100);
        plaintext = created.plaintext();
        var key = created.key();
        key.setAllowedIps("203.0.113.0/24");
        keys.save(key);
    }

    private static RequestPostProcessor address(String ip) {
        return request -> { request.setRemoteAddr(ip); return request; };
    }

    @Test
    void anAllowlistedAddressReachesTheApi() throws Exception {
        mvc.perform(get("/v1/models").with(address("203.0.113.9"))
                        .header("Authorization", "Bearer " + plaintext))
                .andExpect(status().isOk());
    }

    @Test
    void anyOtherAddressIsRejectedAfterAuthentication() throws Exception {
        mvc.perform(get("/v1/models").with(address("198.51.100.9"))
                        .header("Authorization", "Bearer " + plaintext))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("key_ip_not_allowed"));
    }
}
