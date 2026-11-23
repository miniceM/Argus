package com.argus.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.argus.bridge.model.CandidateList;
import com.argus.bridge.model.ConnectionView;
import com.argus.bridge.model.LangfuseCredentials;
import com.argus.bridge.model.DatasetSnapshot;
import com.argus.bridge.model.ObservationList;
import com.argus.bridge.model.ScoreList;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class LangfuseBridgeClientTest {

    private MockRestServiceServer server;
    private LangfuseBridgeClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://bridge.test");
        server = MockRestServiceServer.bindTo(builder).build();
        client = new LangfuseBridgeClient(builder.build(), new ObjectMapper());
    }

    @Test
    void readsConnectionIdentity() {
        server.expect(requestTo("http://bridge.test/api/v1/connection"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        {"verified":true,"project_id":"p-1","base_url":"https://lf.example","checked_at":"2026-11-23T00:00:00Z"}
                        """, MediaType.APPLICATION_JSON));

        ConnectionView view = client.connection();

        assertThat(view.verified()).isTrue();
        assertThat(view.projectId()).isEqualTo("p-1");
        assertThat(view.baseUrl()).isEqualTo("https://lf.example");
        server.verify();
    }

    @Test
    void readsFrozenDatasetSnapshotForExplicitVersion() {
        server.expect(requestTo("http://bridge.test/api/v1/datasets/demo?version=2026-11-01T00:00:00Z"))
                .andRespond(withSuccess("""
                        {"dataset_name":"demo","dataset_id":"ds-1","dataset_version":"2026-11-01T00:00:00+00:00",
                         "snapshot_digest":"abc","items_count":1,
                         "items":[{"id":"i-1","input":{"q":1},"expected_output":{"a":1},"metadata":null}]}
                        """, MediaType.APPLICATION_JSON));

        DatasetSnapshot snapshot = client.dataset("demo", "2026-11-01T00:00:00Z");

        assertThat(snapshot.datasetId()).isEqualTo("ds-1");
        assertThat(snapshot.snapshotDigest()).isEqualTo("abc");
        assertThat(snapshot.items()).hasSize(1);
        assertThat(snapshot.items().get(0).input().path("q").asInt()).isEqualTo(1);
        server.verify();
    }

    @Test
    void readsScoresWithProvenance() {
        server.expect(requestTo("http://bridge.test/api/v1/scores?trace_id=t-1&source=EVAL&limit=50"))
                .andRespond(withSuccess("""
                        {"count":1,"scores":[{"score_id":"s-1","name":"answer_ok","data_type":"BOOLEAN","value":true,
                         "source":"EVAL","trace_id":"t-1","observation_id":"o-1","comment":null,
                         "evaluation_rule_id":"r-1","evaluator_id":"e-1","evaluator_version_id":"v-3"}]}
                        """, MediaType.APPLICATION_JSON));

        ScoreList list = client.scores("t-1", null, null, "EVAL", 50);

        assertThat(list.count()).isEqualTo(1);
        assertThat(list.scores().get(0).dataType()).isEqualTo("BOOLEAN");
        assertThat(list.scores().get(0).evaluationRuleId()).isEqualTo("r-1");
        server.verify();
    }

    @Test
    void mapsBridgeErrorEnvelopeWithoutLeakingUpstreamText() {
        server.expect(requestTo("http://bridge.test/api/v1/connection"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("""
                                {"error":{"code":"BRIDGE_NOT_CONFIGURED","message":"未配置 Langfuse 凭据"}}
                                """));

        assertThatThrownBy(() -> client.connection())
                .isInstanceOfSatisfying(BridgeException.class, ex -> {
                    assertThat(ex.code()).isEqualTo("BRIDGE_NOT_CONFIGURED");
                    assertThat(ex.upstreamStatus()).isEqualTo(503);
                });
    }

    @Test
    void fallsBackToStableCodeWhenEnvelopeIsMissing() {
        server.expect(requestTo("http://bridge.test/api/v1/connection"))
                .andRespond(withStatus(HttpStatus.BAD_GATEWAY).body("not-json"));

        assertThatThrownBy(() -> client.connection())
                .isInstanceOfSatisfying(BridgeException.class, ex -> {
                    assertThat(ex.code()).isEqualTo("BRIDGE_UNAVAILABLE");
                    assertThat(ex.upstreamStatus()).isEqualTo(502);
                });
    }

    @Test
    void readsManagedScoreCandidatesIncludingUnverified() {
        server.expect(requestTo("http://bridge.test/api/v1/managed-score-candidates?environment=poc"))
                .andRespond(withSuccess("""
                        {"environment":"poc","count":2,"candidates":[
                          {"rule_id":"r-1","evaluator_id":"e-1","evaluator_name":"judge","evaluator_type":"llm_as_judge",
                           "data_type":"boolean","score_name":"answer_ok","verified":true,"enabled":true,"sampling":1.0},
                          {"rule_id":"r-2","evaluator_id":"e-2","evaluator_name":"code","evaluator_type":"code",
                           "data_type":null,"score_name":null,"verified":false,"enabled":true,"sampling":1.0}]}
                        """, MediaType.APPLICATION_JSON));

        CandidateList list = client.candidates("poc");

        assertThat(list.count()).isEqualTo(2);
        assertThat(list.candidates().get(0).verified()).isTrue();
        assertThat(list.candidates().get(0).scoreName()).isEqualTo("answer_ok");
        assertThat(list.candidates().get(1).verified()).isFalse();
        assertThat(list.candidates().get(1).scoreName()).isNull();
        server.verify();
    }

    @Test
    void readsObservationSummaries() {
        server.expect(requestTo("http://bridge.test/api/v1/observations?trace_id=t-1&limit=20"))
                .andRespond(withSuccess("""
                        {"count":1,"observations":[{"observation_id":"o-1","trace_id":"t-1","name":"remote-agent-http",
                         "type":"TOOL","parent_observation_id":null,"start_time":"2026-11-01T00:00:00Z",
                         "end_time":null,"level":null,"environment":"poc"}]}
                        """, MediaType.APPLICATION_JSON));

        ObservationList list = client.observations("t-1", 20);

        assertThat(list.count()).isEqualTo(1);
        assertThat(list.observations().get(0).name()).isEqualTo("remote-agent-http");
        server.verify();
    }

    @Test
    void forwardsPerRequestCredentialsAsHeaders() {
        server.expect(requestTo("http://bridge.test/api/v1/connection"))
                .andExpect(header("X-Langfuse-Base-Url", "https://lf.example"))
                .andExpect(header("X-Langfuse-Public-Key", "pk-1"))
                .andExpect(header("X-Langfuse-Secret-Key", "sk-1"))
                .andExpect(header("X-Langfuse-Project-Id", "p-1"))
                .andRespond(withSuccess("""
                        {"verified":true,"project_id":"p-1","base_url":"https://lf.example","checked_at":"2026-11-23T00:00:00Z"}
                        """, MediaType.APPLICATION_JSON));

        client.connection(new LangfuseCredentials("https://lf.example", "pk-1", "sk-1", "p-1"));

        server.verify();
    }

    @Test
    void omitsCredentialHeadersWhenNotProvided() {
        server.expect(requestTo("http://bridge.test/api/v1/connection"))
                .andExpect(request -> assertThat(request.getHeaders().containsKey("X-Langfuse-Public-Key")).isFalse())
                .andRespond(withSuccess("""
                        {"verified":true,"project_id":"p-1","base_url":"https://lf.example","checked_at":"2026-11-23T00:00:00Z"}
                        """, MediaType.APPLICATION_JSON));

        client.connection();

        server.verify();
    }
}
