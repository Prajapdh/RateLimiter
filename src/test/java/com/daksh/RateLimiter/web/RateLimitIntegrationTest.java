package com.daksh.RateLimiter.web;

import com.daksh.RateLimiter.FakeClock;
import com.daksh.RateLimiter.demo.DemoController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end through the real interceptor and controller. Limits come from application-test.yml:
 * STANDARD org 5 (1/s), read 4 (2/s), write 2 (0.5/s); PREMIUM write 4. The clock only moves when advanced.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD) // fresh buckets per test
class RateLimitIntegrationTest {

    private static final String KEY = "X-API-Key";

    @TestConfiguration
    static class ClockConfig {
        @Bean
        @Primary
        FakeClock fakeClock() {
            return new FakeClock();
        }
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private FakeClock clock;

    @MockitoSpyBean
    private DemoController controller;

    private ResultActions getOrders(String apiKey) throws Exception {
        return mvc.perform(get("/api/orders").header(KEY, apiKey));
    }

    private ResultActions postOrder(String apiKey) throws Exception {
        return mvc.perform(post("/api/orders").header(KEY, apiKey));
    }

    @Test
    void missingApiKeyIsRejectedWith401BeforeTheController() throws Exception {
        mvc.perform(get("/api/orders"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.error").value("Unauthorized"))
                .andExpect(jsonPath("$.message").value("Missing X-API-Key header"));

        verify(controller, never()).listOrders();
    }

    @Test
    void unknownApiKeyIsRejectedWith401BeforeTheController() throws Exception {
        postOrder("not-a-real-key")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.message").value("Invalid API key"));

        verify(controller, never()).createOrder(any());
    }

    @Test
    void allowedResponsesCarryRateLimitHeaders() throws Exception {
        // most constrained bucket is the read bucket: 4 -> 3 -> 2 (org: 5 -> 4 -> 3)
        getOrders("std-key").andExpect(status().isOk())
                .andExpect(header().string("X-RateLimit-Limit", "4"))
                .andExpect(header().string("X-RateLimit-Remaining", "3"));
        getOrders("std-key").andExpect(status().isOk())
                .andExpect(header().string("X-RateLimit-Remaining", "2"));
    }

    @Test
    void exceedingTheWriteLimitReturns429WithoutCallingTheController() throws Exception {
        postOrder("std-key").andExpect(status().isCreated());
        postOrder("std-key").andExpect(status().isCreated());

        postOrder("std-key")
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "2"))   // 1 token at 0.5/s
                .andExpect(header().string("X-RateLimit-Limit", "2"))
                .andExpect(header().string("X-RateLimit-Remaining", "0"))
                .andExpect(jsonPath("$.status").value(429))
                .andExpect(jsonPath("$.error").value("Too Many Requests"))
                .andExpect(jsonPath("$.limitType").value("ENDPOINT"))
                .andExpect(jsonPath("$.retryAfterSeconds").value(2))
                .andExpect(jsonPath("$.path").value("/api/orders"))
                .andExpect(jsonPath("$.method").value("POST"))
                .andExpect(jsonPath("$.message").isNotEmpty())
                .andExpect(jsonPath("$.timestamp").isNotEmpty());

        verify(controller, times(2)).createOrder(any());
    }

    @Test
    void writesAreStricterThanReadsAndRejectedWritesDoNotSpendOrgQuota() throws Exception {
        postOrder("std-key").andExpect(status().isCreated());
        postOrder("std-key").andExpect(status().isCreated());
        postOrder("std-key").andExpect(status().isTooManyRequests());   // write bucket empty, org has 3

        // Reads on the same route still work. Exactly 3 succeed: had the rejected POST been charged
        // to the org, only 2 would.
        getOrders("std-key").andExpect(status().isOk());
        getOrders("std-key").andExpect(status().isOk());
        getOrders("std-key").andExpect(status().isOk());

        getOrders("std-key")
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.limitType").value("ORG"))
                .andExpect(header().string("Retry-After", "1"));      // org refills 1/s
    }

    @Test
    void differentPathVariablesShareOneRouteBucket() throws Exception {
        // read limit is 4 while the org still has 5: the 5th call fails on the endpoint bucket
        for (int id = 1; id <= 4; id++) {
            mvc.perform(get("/api/orders/" + id).header(KEY, "std-key")).andExpect(status().isOk());
        }
        mvc.perform(get("/api/orders/5").header(KEY, "std-key"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.limitType").value("ENDPOINT"));

        verify(controller, times(4)).getOrder(anyLong());
    }

    @Test
    void exhaustingOneOrganizationDoesNotAffectAnother() throws Exception {
        postOrder("std-key").andExpect(status().isCreated());
        postOrder("std-key").andExpect(status().isCreated());
        for (int i = 0; i < 3; i++) {
            getOrders("std-key").andExpect(status().isOk());
        }
        getOrders("std-key").andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.limitType").value("ORG"));

        // same tier, different organization: untouched buckets
        getOrders("std-key-2").andExpect(status().isOk())
                .andExpect(header().string("X-RateLimit-Remaining", "3"));
        postOrder("std-key-2").andExpect(status().isCreated());
    }

    @Test
    void premiumTierAllowsMoreWritesThanStandard() throws Exception {
        for (int i = 0; i < 4; i++) {
            postOrder("prem-key").andExpect(status().isCreated());
        }
        postOrder("prem-key").andExpect(status().isTooManyRequests());

        postOrder("std-key").andExpect(status().isCreated());
        postOrder("std-key").andExpect(status().isCreated());
        postOrder("std-key").andExpect(status().isTooManyRequests());
    }

    @Test
    void requestSucceedsAfterWaitingRetryAfterButNotBefore() throws Exception {
        postOrder("std-key");
        postOrder("std-key");
        postOrder("std-key").andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "2"));

        clock.advanceMillis(1_000);   // only half a token
        postOrder("std-key").andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "1"));

        clock.advanceMillis(1_000);   // a full token after the advertised 2 seconds
        postOrder("std-key").andExpect(status().isCreated());
    }
}
