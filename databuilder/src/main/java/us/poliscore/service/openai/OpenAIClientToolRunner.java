package us.poliscore.service.openai;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import com.openai.client.OpenAIClient;
import com.openai.core.JsonValue;
import com.openai.models.responses.EasyInputMessage;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseCreateParams;
import com.openai.models.responses.ResponseFunctionToolCall;
import com.openai.models.responses.ResponseIncludable;
import com.openai.models.responses.ResponseInputItem;
import com.openai.models.responses.ResponseStatus;

/** Run Responses API function calls locally, preserving the stateless conversation between turns. */
public final class OpenAIClientToolRunner {
	private OpenAIClientToolRunner() {}

	public static Response complete(OpenAIClient client, ResponseCreateParams request,
			Function<ResponseFunctionToolCall, String> execute, Duration timeout, int maxFunctionCalls) {
		var initial = request.input().orElseThrow(() -> new IllegalArgumentException("Responses input is required"));
		var conversation = new ArrayList<ResponseInputItem>(initial.response().orElseGet(() -> List.of(
				ResponseInputItem.ofEasyInputMessage(EasyInputMessage.builder().role(EasyInputMessage.Role.USER)
						.content(initial.text().orElseThrow()).build()))));
		var builder = request.toBuilder().store(false);
		var includes = new ArrayList<>(request.include().orElse(List.of()));
		if (!includes.contains(ResponseIncludable.REASONING_ENCRYPTED_CONTENT)) includes.add(ResponseIncludable.REASONING_ENCRYPTED_CONTENT);
		builder.include(includes);
		long deadline = System.nanoTime() + timeout.toNanos();
		int functionCalls = 0;
		while (true) {
			long remaining = deadline - System.nanoTime();
			if (remaining <= 0) throw new IllegalStateException("OpenAI function-tool generation exceeded its time budget");
			Response response = client.withOptions(options -> options.timeout(Duration.ofNanos(remaining)).maxRetries(0))
					.responses().create(builder.inputOfResponse(List.copyOf(conversation)).build());
			if (response.error().isPresent() || response.status().filter(ResponseStatus.COMPLETED::equals).isEmpty()) {
				throw new IllegalStateException("OpenAI function-tool response did not complete");
			}
			var calls = response.output().stream().flatMap(item -> item.functionCall().stream()).toList();
			if (calls.isEmpty()) return response;
			functionCalls += calls.size();
			if (functionCalls > maxFunctionCalls) throw new IllegalStateException("OpenAI exceeded its function-tool call budget");

			// Include the reasoning and hosted-tool items as well as the function calls, since store=false.
			response.output().stream().map(item -> JsonValue.from(item).convert(ResponseInputItem.class)).forEach(conversation::add);
			for (var call : calls) {
				conversation.add(ResponseInputItem.ofFunctionCallOutput(ResponseInputItem.FunctionCallOutput.builder()
						.callId(call.callId()).output(execute.apply(call)).build()));
			}
		}
	}
}
