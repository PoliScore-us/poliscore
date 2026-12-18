package us.poliscore.service.openai;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.core.JsonValue;
import com.openai.models.responses.FunctionTool;
import com.openai.models.responses.ResponseFunctionToolCall;

import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import us.poliscore.model.LegislativeNamespace;
import us.poliscore.service.openai.PoliscoreRecordLookup.LookupRecord;
import us.poliscore.service.openai.PoliscoreRecordLookup.Reference;

/** OpenAI function tools for looking up published PoliScore records. */
@ApplicationScoped
public class PoliscoreRecordTools {
	public static final String SEARCH_BILLS = "poliscore_search_bills";
	public static final String GET_BILL = "poliscore_get_bill";
	public static final String SEARCH_LEGISLATORS = "poliscore_search_legislators";
	public static final String GET_LEGISLATOR = "poliscore_get_legislator";

	private static final ObjectMapper JSON = new ObjectMapper();

	@Inject PoliscoreRecordLookup lookup;

	public record Result(String output, List<Reference> references) {}

	public List<FunctionTool> definitions() {
		return List.of(
				searchTool(SEARCH_BILLS, "Search PoliScore bills by bill number (such as H.R. 1234), title, or subject. Returns matching record IDs, canonical PoliScore links, and basic bill information."),
				getTool(GET_BILL, "Retrieve a specific PoliScore bill by its exact record ID. Returns the bill's canonical link, status, sponsor, recent action, and available PoliScore analysis, grade, and summaries."),
				searchTool(SEARCH_LEGISLATORS, "Search PoliScore legislators by name or person code. Returns matching legislators, session-specific record IDs, and canonical PoliScore profile links. Try the surname if a nickname or full name returns no results."),
				getTool(GET_LEGISLATOR, "Retrieve a specific PoliScore legislator by exact record ID. Returns the canonical profile link, party, chamber, district, and available PoliScore analysis and grade."));
	}

	public Result execute(ResponseFunctionToolCall call) {
		try {
			JsonNode args = JSON.readTree(call.arguments());
			if (args == null || !args.isObject()) return error("Expected a JSON object of tool arguments.");
			return switch (call.name()) {
				case SEARCH_BILLS -> searchResult(lookup.searchBills(requiredText(args, "query", 200), namespace(args), year(args)));
				case GET_BILL -> getResult(lookup.getBill(recordId(args, "BIL", 6)));
				case SEARCH_LEGISLATORS -> searchResult(lookup.searchLegislators(requiredText(args, "query", 200), namespace(args), year(args)));
				case GET_LEGISLATOR -> getResult(lookup.getLegislator(recordId(args, "LEG", 5)));
				default -> error("Unknown PoliScore record tool.");
			};
		} catch (JsonProcessingException | IllegalArgumentException e) {
			return error("Invalid tool arguments. Use the declared query, namespace, year, or exact record ID.");
		} catch (NoSuchElementException e) {
			return error("PoliScore does not have the requested legislative session.");
		} catch (RuntimeException e) {
			Log.warn("PoliScore record lookup failed for " + call.name(), e);
			return error("PoliScore record lookup is temporarily unavailable.");
		}
	}

	private static Result searchResult(List<LookupRecord> records) {
		var output = JSON.createObjectNode();
		var results = output.putArray("results");
		records.forEach(record -> results.add(record.data()));
		return new Result(output.toString(), records.stream().map(LookupRecord::reference).toList());
	}

	private static Result getResult(Optional<LookupRecord> found) {
		if (found.isEmpty()) return error("No PoliScore record was found for that ID. Search for the record to obtain its exact ID.");
		var record = found.get();
		return new Result(JSON.createObjectNode().set("record", record.data()).toString(), List.of(record.reference()));
	}

	private static Result error(String message) {
		return new Result(JSON.createObjectNode().put("error", message).toString(), List.of());
	}

	private static FunctionTool searchTool(String name, String description) {
		return tool(name, description, Map.of(
				"query", Map.of("type", "string", "description", "Bill number, title, topic, or legislator name or person code, depending on the tool."),
				"namespace", Map.of("type", List.of("string", "null"), "description", "Legislative namespace, such as us/congress or us/az. Null defaults to US Congress."),
				"year", Map.of("type", List.of("integer", "null"), "description", "Year within the legislative session, such as 2026. Null searches available sessions, prioritizing relevant records.")),
				List.of("query", "namespace", "year"));
	}

	private static FunctionTool getTool(String name, String description) {
		return tool(name, description, Map.of("id", Map.of("type", "string", "description", "Exact PoliScore record ID returned by a search or supplied record.")), List.of("id"));
	}

	private static FunctionTool tool(String name, String description, Map<String, ?> properties, List<String> required) {
		return FunctionTool.builder().name(name).description(description).strict(true)
				.parameters(FunctionTool.Parameters.builder()
						.putAdditionalProperty("type", JsonValue.from("object"))
						.putAdditionalProperty("properties", JsonValue.from(properties))
						.putAdditionalProperty("required", JsonValue.from(required))
						.putAdditionalProperty("additionalProperties", JsonValue.from(false)).build())
				.build();
	}

	private static String requiredText(JsonNode args, String field, int max) {
		var value = args.path(field);
		if (!value.isTextual() || value.asText().isBlank() || value.asText().length() > max) {
			throw new IllegalArgumentException("Invalid " + field);
		}
		return value.asText().strip();
	}

	private static LegislativeNamespace namespace(JsonNode args) {
		var value = args.path("namespace");
		if (value.isMissingNode() || value.isNull()) return LegislativeNamespace.US_CONGRESS;
		return LegislativeNamespace.of(requiredText(args, "namespace", 40));
	}

	private static Integer year(JsonNode args) {
		var value = args.path("year");
		if (value.isMissingNode() || value.isNull()) return null;
		if (!value.isIntegralNumber() || !value.canConvertToInt()) throw new IllegalArgumentException("Invalid year");
		return value.asInt();
	}

	private static String recordId(JsonNode args, String kind, int parts) {
		String id = requiredText(args, "id", 200);
		if (!id.startsWith(kind + "/us/") || id.split("/", -1).length != parts || !id.matches("[A-Za-z0-9/_\\-.]+")) {
			throw new IllegalArgumentException("Invalid PoliScore record ID");
		}
		return id;
	}
}
