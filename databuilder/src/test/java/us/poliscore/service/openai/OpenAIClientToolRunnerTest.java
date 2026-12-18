package us.poliscore.service.openai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.models.responses.ResponseCreateParams;
import com.sun.net.httpserver.HttpServer;

class OpenAIClientToolRunnerTest {
	@Test
	void replaysReasoningAndFunctionOutputsWithoutServerSideStorage() throws Exception {
		var json = new ObjectMapper();
		var requests = new CopyOnWriteArrayList<JsonNode>();
		var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/v1/responses", exchange -> {
			requests.add(json.readTree(exchange.getRequestBody()));
			var first = requests.size() == 1;
			var output = first ? List.of(
					Map.of("type", "reasoning", "id", "rs_test", "summary", List.of(), "encrypted_content", "encrypted-test"),
					Map.of("type", "web_search_call", "id", "ws_test", "status", "completed", "action", Map.of("type", "search", "query", "test")),
					Map.of("type", "function_call", "id", "fc_test", "call_id", "call_test", "name", PoliscoreRecordTools.GET_BILL,
							"arguments", "{\"id\":\"BIL/us/congress/119/hr/1\"}", "status", "completed"))
					: List.of(Map.of("type", "message", "id", "msg_test", "role", "assistant", "status", "completed", "content", List.of(
							Map.of("type", "output_text", "text", "Done", "annotations", List.of(), "logprobs", List.of()))));
			var body = json.writeValueAsBytes(Map.of("id", "resp_" + requests.size(), "object", "response", "created_at", 1,
					"status", "completed", "output", output));
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, body.length);
			try (var stream = exchange.getResponseBody()) { stream.write(body); }
		});
		server.start();
		var client = OpenAIOkHttpClient.builder().apiKey("local-mock")
				.baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1").build();
		try {
			var params = ResponseCreateParams.builder().model("gpt-6.3-astra").input("Write an article");
			new PoliscoreRecordTools().definitions().forEach(params::addTool);
			var response = OpenAIClientToolRunner.complete(client, params.build(), call -> {
				assertEquals(PoliscoreRecordTools.GET_BILL, call.name());
				assertEquals("call_test", call.callId());
				return "{\"record\":\"test\"}";
			}, Duration.ofSeconds(10), 4);
			assertEquals(2, requests.size());
			assertEquals("Done", response.output().getFirst().message().orElseThrow().content().getFirst().outputText().orElseThrow().text());
			for (var request : requests) {
				assertFalse(request.path("store").asBoolean(true));
				assertTrue(request.path("include").toString().contains("reasoning.encrypted_content"));
				assertEquals(4, request.path("tools").size());
			}
			var continuation = requests.getLast().path("input");
			assertEquals("encrypted-test", continuation.get(1).path("encrypted_content").asText());
			assertEquals("ws_test", continuation.get(2).path("id").asText());
			assertEquals("call_test", continuation.get(3).path("call_id").asText());
			assertEquals("call_test", continuation.get(4).path("call_id").asText());
			assertEquals("{\"record\":\"test\"}", continuation.get(4).path("output").asText());
		} finally {
			server.stop(0);
			client.close();
		}
	}
}
