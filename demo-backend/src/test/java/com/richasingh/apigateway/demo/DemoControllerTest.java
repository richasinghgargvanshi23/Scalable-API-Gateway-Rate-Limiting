package com.richasingh.apigateway.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest({DemoController.class, OrderController.class})
class DemoControllerTest {

    @Autowired
    private MockMvc mvc;

    @Test
    void echoReportsMethodPathQueryHeadersAndBody() throws Exception {
        mvc.perform(post(URI.create("/echo/a/b?x=1&y=two%20words")).contentType(MediaType.TEXT_PLAIN).content("hello")
                        .header("X-Custom", "value"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.method").value("POST"))
                .andExpect(jsonPath("$.path").value("/echo/a/b"))
                .andExpect(jsonPath("$.query").value("x=1&y=two%20words"))
                .andExpect(jsonPath("$.headers.x-custom").value("value"))
                .andExpect(jsonPath("$.body").value("hello"));
    }

    @Test
    void echoAcceptsEveryCommonMethod() throws Exception {
        mvc.perform(get("/echo")).andExpect(jsonPath("$.method").value("GET"))
                .andExpect(jsonPath("$.body").value(nullValue()));
        mvc.perform(put("/echo").content("p")).andExpect(jsonPath("$.method").value("PUT"));
        mvc.perform(patch("/echo").content("p")).andExpect(jsonPath("$.method").value("PATCH"));
        mvc.perform(delete("/echo")).andExpect(jsonPath("$.method").value("DELETE"));
    }

    @Test
    void echoNeverReflectsCredentialHeaders() throws Exception {
        mvc.perform(get("/echo").header("Authorization", "Bearer secret-token").header("Cookie", "s=secret")
                        .header("X-API-Key", "agw_secret"))
                .andExpect(jsonPath("$.headers.authorization").value("<present>"))
                .andExpect(jsonPath("$.headers.cookie").value("<present>"))
                .andExpect(jsonPath("$.headers.x-api-key").value("<present>"));
    }

    @Test
    void echoRejectsOversizedBodies() throws Exception {
        mvc.perform(post("/echo").content(new byte[DemoController.MAX_ECHO_BODY_BYTES + 1]))
                .andExpect(status().isContentTooLarge());
    }

    @Test
    void statusEndpointAnswersWithTheRequestedStatus() throws Exception {
        mvc.perform(get("/status/201")).andExpect(status().isCreated()).andExpect(jsonPath("$.status").value(201));
        mvc.perform(get("/status/404")).andExpect(status().isNotFound());
        mvc.perform(get("/status/503")).andExpect(status().isServiceUnavailable());
        mvc.perform(get("/status/700")).andExpect(status().isBadRequest());
        mvc.perform(get("/status/100")).andExpect(status().isBadRequest());
    }

    @Test
    void delayEndpointWaitsAndValidatesItsBound() throws Exception {
        long start = System.nanoTime();
        mvc.perform(get("/delay/150")).andExpect(status().isOk()).andExpect(jsonPath("$.delayedMs").value(150));
        assertThat((System.nanoTime() - start) / 1_000_000).isGreaterThanOrEqualTo(150);

        mvc.perform(get("/delay/30001")).andExpect(status().isBadRequest());
        mvc.perform(get("/delay/-1")).andExpect(status().isBadRequest());
    }

    @Test
    void failEndpointAlwaysAnswers500() throws Exception {
        mvc.perform(get("/fail")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("Simulated backend failure"));
        mvc.perform(post("/fail")).andExpect(status().isInternalServerError());
    }

    @Test
    void redirectPointsToTheFixedMetadataAddress() throws Exception {
        mvc.perform(get("/redirect")).andExpect(status().isFound())
                .andExpect(header().string("Location", DemoController.REDIRECT_TARGET));
    }

    @Test
    void ordersSupportCreateReadListAndDelete() throws Exception {
        mvc.perform(post("/orders").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"item\":\"Keyboard\",\"quantity\":2,\"price\":49.90}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/orders/1"))
                .andExpect(jsonPath("$.id").value(1))
                .andExpect(jsonPath("$.item").value("Keyboard"));
        mvc.perform(get("/orders/1")).andExpect(status().isOk()).andExpect(jsonPath("$.quantity").value(2));
        mvc.perform(get("/orders")).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1));
        mvc.perform(delete("/orders/1")).andExpect(status().isNoContent());
        mvc.perform(get("/orders/1")).andExpect(status().isNotFound());
        mvc.perform(delete("/orders/1")).andExpect(status().isNotFound());
    }

    @Test
    void invalidOrdersAreRejected() throws Exception {
        mvc.perform(post("/orders").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"item\":\"\",\"quantity\":0,\"price\":-1}"))
                .andExpect(status().isBadRequest());
    }
}
