package us.poliscore.service.openai;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.TreeSet;

import org.apache.commons.lang3.StringUtils;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import jakarta.persistence.Tuple;
import jakarta.transaction.Transactional;
import us.poliscore.PoliscoreDataset.DeploymentConfig;
import us.poliscore.model.IssueStats;
import us.poliscore.model.LegislativeNamespace;
import us.poliscore.model.TrackedIssue;
import us.poliscore.model.bill.Bill;
import us.poliscore.model.bill.Bill.BillAction;
import us.poliscore.model.bill.Bill.BillSponsor;
import us.poliscore.model.bill.BillInterpretation;
import us.poliscore.model.bill.BillStatus;
import us.poliscore.model.legislator.Legislator;
import us.poliscore.model.legislator.Legislator.LegislativeTerm;
import us.poliscore.model.legislator.Legislator.LegislatorName;
import us.poliscore.model.legislator.LegislatorInterpretation;
import us.poliscore.service.PoliscoreConfigService;
import us.poliscore.service.SessionInfoService;
import us.poliscore.service.storage.PostgresSchemaSupport;

/** Bounded, read-only lookups of the legislative records available to the generator. */
@ApplicationScoped
public class PoliscoreRecordLookup {
	private static final ObjectMapper JSON = new ObjectMapper();
	private static final int SEARCH_LIMIT = 10;
	private static final int QUERY_TIMEOUT_MS = 5000;

	@Inject EntityManager entityManager;
	@Inject PostgresSchemaSupport schema;
	@Inject PoliscoreConfigService config;

	public record Reference(String id, String poliscoreUrl, List<String> names, String billReference) {
		public boolean isBill() { return billReference != null; }
	}

	public record LookupRecord(Reference reference, ObjectNode data) {}

	@Transactional
	public List<LookupRecord> searchBills(String query, LegislativeNamespace namespace, Integer year) {
		String names = "concat_ws(' ', b.name, b.interpretation->>'genBillTitle', b.interpretation->>'otherNames', b.interpretation->>'topics')";
		String exactRef = "lower(concat(b.type, b.number))";
		String text = """
				SELECT b.id, b.name, b.interpretation->>'genBillTitle', b.type, b.number,
					b.introduceddate, b.status->>'description', b.interpretation IS NOT NULL
				FROM %s b WHERE b.id LIKE :prefix%s AND (
					b.id = :query OR %s = :reference OR lower(%s) LIKE :pattern ESCAPE '!'
					OR to_tsvector('english', %s) @@ plainto_tsquery('english', :query))
				ORDER BY CASE WHEN b.id = :query OR %s = :reference THEN 0
					WHEN lower(b.name) = lower(:query) THEN 1 ELSE 2 END,
					ts_rank_cd(to_tsvector('english', %s), plainto_tsquery('english', :query)) DESC,
					b.introduceddate DESC NULLS LAST, b.id
				""".formatted(schema.qualifyTable("bill"), year == null ? "" : " AND b.storage_bucket = :bucket", exactRef,
						names, names, exactRef, names);
		Query search = entityManager.createNativeQuery(text)
				.setParameter("reference", normalizeBillReference(query));
		bindSearch(search, query, Bill.ID_CLASS_PREFIX, namespace, year);
		return rows(search).stream().map(row -> {
			String id = row[0].toString();
			String title = string(row[1]);
			String generatedTitle = string(row[2]);
			var reference = reference(id, string(row[3]) + row[4], title, generatedTitle);
			var record = base(reference).put("title", title).put("generatedTitle", generatedTitle)
					.put("billType", string(row[3])).put("billNumber", ((Number) row[4]).intValue())
					.put("introducedOn", string(row[5])).put("status", string(row[6]))
					.put("analysisAvailable", Boolean.TRUE.equals(row[7]));
			return new LookupRecord(reference, record);
		}).toList();
	}

	@Transactional
	public Optional<LookupRecord> getBill(String id) {
		var rows = entityManager.createQuery("""
				SELECT b.id AS id, b.name AS title, b.officialUrl AS officialUrl, b.type AS type, b.number AS number,
					b.introducedDate AS introducedDate, COALESCE(b.lastActionDate, b.introducedDate) AS lastActionDate,
					b.status AS status, b.actions AS actions, b.sponsor AS sponsor, b.interpretation AS interpretation
				FROM Bill b WHERE b.id = :id
				""", Tuple.class).setParameter("id", id).setMaxResults(1)
				.setHint("org.hibernate.readOnly", true).setHint("jakarta.persistence.query.timeout", QUERY_TIMEOUT_MS).getResultList();
		return rows.stream().findFirst().map(row -> {
			var analysis = row.get("interpretation", BillInterpretation.class);
			String title = row.get("title", String.class);
			String generatedTitle = analysis == null ? null : analysis.getGenBillTitle();
			String type = row.get("type", String.class);
			int number = row.get("number", Integer.class);
			var reference = reference(id, type + number, title, generatedTitle);
			var status = row.get("status", BillStatus.class);
			var record = base(reference).put("title", title).put("generatedTitle", generatedTitle)
					.put("billType", type).put("billNumber", number).put("officialUrl", row.get("officialUrl", String.class))
					.put("introducedOn", string(row.get("introducedDate"))).put("lastActionOn", string(row.get("lastActionDate")))
					.put("status", status == null ? null : status.getDescription()).put("analysisAvailable", analysis != null);
			@SuppressWarnings("unchecked")
			List<BillAction> actions = (List<BillAction>) row.get("actions");
			LocalDate lastAction = row.get("lastActionDate", LocalDate.class);
			if (actions != null && lastAction != null) {
				actions.reversed().stream().filter(action -> lastAction.equals(action.getDate()))
						.map(BillAction::getDescription).filter(StringUtils::isNotBlank).findFirst()
						.ifPresent(description -> record.put("latestAction", excerpt(description, 500)));
			}
			var sponsor = row.get("sponsor", BillSponsor.class);
			if (sponsor != null) {
				record.putObject("sponsor").put("legislatorId", sponsor.getLegislatorId())
						.put("name", fullName(sponsor.getName())).put("party", string(sponsor.getParty()));
			}
			if (analysis != null) {
				putGrade(record, reference, analysis.getIssueStats());
				record.put("analysisDate", analysis.getLastUpdate() != null ? analysis.getLastUpdate().toLocalDate().toString()
						: analysis.getMetadata() == null ? null : string(analysis.getMetadata().getDate()));
				record.put("summary", excerpt(StringUtils.firstNonBlank(analysis.getShortExplain(), analysis.getNeutralSummary()), 1400));
				record.put("neutralSummary", excerpt(analysis.getNeutralSummary(), 1400));
			}
			return new LookupRecord(reference, record);
		});
	}

	@Transactional
	public List<LookupRecord> searchLegislators(String query, LegislativeNamespace namespace, Integer year) {
		String names = "concat_ws(' ', l.name->>'official_full', l.name->>'first', l.name->>'last')";
		String text = """
				SELECT id, full_name, first_name, last_name, location, analyzed FROM (
					SELECT l.id, l.name->>'official_full' AS full_name, l.name->>'first' AS first_name,
						l.name->>'last' AS last_name, l.location_value AS location, l.interpretation IS NOT NULL AS analyzed,
						CASE WHEN l.id = :query OR lower(split_part(l.id, '/', 5)) = lower(:query) THEN 0
							WHEN lower(l.name->>'official_full') = lower(:query) THEN 1 ELSE 2 END AS match_rank,
						ROW_NUMBER() OVER (PARTITION BY split_part(l.id, '/', 5) ORDER BY l.storage_bucket DESC, l.id) AS session_rank
					FROM %s l WHERE l.id LIKE :prefix%s AND (
						l.id = :query OR lower(split_part(l.id, '/', 5)) = lower(:query)
						OR lower(%s) LIKE :pattern ESCAPE '!'
						OR to_tsvector('english', %s) @@ plainto_tsquery('english', :query))
				) matches WHERE session_rank = 1 ORDER BY match_rank, full_name, id
				""".formatted(schema.qualifyTable("legislator"), year == null ? "" : " AND l.storage_bucket = :bucket", names, names);
		Query search = entityManager.createNativeQuery(text);
		bindSearch(search, query, Legislator.ID_CLASS_PREFIX, namespace, year);
		return rows(search).stream().map(row -> {
			String id = row[0].toString();
			String name = StringUtils.firstNonBlank(string(row[1]), joinName(string(row[2]), string(row[3])));
			var reference = reference(id, null, name, joinName(string(row[2]), string(row[3])));
			var record = base(reference).put("name", name).put("location", string(row[4]))
					.put("analysisAvailable", Boolean.TRUE.equals(row[5]));
			return new LookupRecord(reference, record);
		}).toList();
	}

	@Transactional
	public Optional<LookupRecord> getLegislator(String id) {
		var rows = entityManager.createQuery("""
				SELECT l.id AS id, l.name AS name, l.officialUrl AS officialUrl, l.terms AS terms, l.interpretation AS interpretation
				FROM Legislator l WHERE l.id = :id
				""", Tuple.class).setParameter("id", id).setMaxResults(1)
				.setHint("org.hibernate.readOnly", true).setHint("jakarta.persistence.query.timeout", QUERY_TIMEOUT_MS).getResultList();
		return rows.stream().findFirst().map(row -> {
			var name = row.get("name", LegislatorName.class);
			var reference = reference(id, null, fullName(name), name == null ? null : joinName(name.getFirst(), name.getLast()));
			var analysis = row.get("interpretation", LegislatorInterpretation.class);
			var record = base(reference).put("name", fullName(name)).put("officialUrl", row.get("officialUrl", String.class))
					.put("analysisAvailable", analysis != null);
			@SuppressWarnings("unchecked")
			TreeSet<LegislativeTerm> terms = (TreeSet<LegislativeTerm>) row.get("terms");
			if (terms != null) {
				var legislator = new Legislator();
				legislator.setId(id);
				legislator.setTerms(terms);
				var term = legislator.getSessionTerm();
				if (term != null) {
					record.put("party", string(term.getParty())).put("chamber", string(term.getChamber()))
							.put("state", string(term.getState())).put("district", term.getDistrict());
				}
			}
			if (analysis != null) {
				putGrade(record, reference, analysis.getIssueStats());
				record.put("analysisDate", analysis.getMetadata() == null ? null : string(analysis.getMetadata().getDate()));
				record.put("summary", excerpt(StringUtils.firstNonBlank(analysis.getShortExplain(), analysis.getLongExplain()), 1400));
			}
			return new LookupRecord(reference, record);
		});
	}

	private void bindSearch(Query search, String query, String kind, LegislativeNamespace namespace, Integer year) {
		search.setParameter("query", query).setParameter("prefix", kind + "/" + namespace.getNamespace() + "/%")
				.setParameter("pattern", "%" + query.toLowerCase(Locale.ROOT).replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%");
		if (year != null) {
			var session = SessionInfoService.lookupRegularSession(namespace, year);
			String bucket = Bill.ID_CLASS_PREFIX.equals(kind) && !LegislativeNamespace.US_CONGRESS.equals(namespace)
					? Integer.toString(session.getEndDate().getYear()) : session.getCode();
			search.setParameter("bucket", kind + "/" + namespace.getNamespace() + "/" + bucket);
		}
		search.setMaxResults(SEARCH_LIMIT).setHint("org.hibernate.readOnly", true).setHint("jakarta.persistence.query.timeout", QUERY_TIMEOUT_MS);
	}

	@SuppressWarnings("unchecked")
	private static List<Object[]> rows(Query query) { return query.getResultList(); }

	private ObjectNode base(Reference reference) {
		return JSON.createObjectNode().put("id", reference.id()).put("poliscoreUrl", reference.poliscoreUrl())
				.put("namespace", namespace(reference.id()).getNamespace()).put("sessionYear", sessionYear(reference.id()));
	}

	private void putGrade(ObjectNode record, Reference reference, IssueStats stats) {
		Integer score = stats == null || stats.getStats() == null ? null : stats.getStats().get(TrackedIssue.OverallBenefitToSociety);
		if (score == null || IssueStats.NA.equals(score)) return;
		float multiplier = config.getConfiguredDeployments().stream()
				.filter(deployment -> namespace(reference.id()).equals(deployment.getNamespace()) && sessionYear(reference.id()) == deployment.getYear())
				.findFirst().map(DeploymentConfig::getMultiplier).orElse(1.0f);
		record.put("overallGrade", stats.getLetterGrade(multiplier));
	}

	public static Reference reference(String id, String billReference, String... names) {
		return new Reference(id, poliscoreUrl(id), Arrays.stream(names).filter(StringUtils::isNotBlank).distinct().toList(),
				billReference == null ? null : normalizeBillReference(billReference));
	}

	public static String poliscoreUrl(String id) {
		String[] parts = id.split("/");
		var namespace = namespace(id);
		String prefix = "https://poliscore.us/" + sessionYear(id) + (namespace == LegislativeNamespace.US_CONGRESS ? "" : "/" + parts[2]);
		if (Bill.ID_CLASS_PREFIX.equals(parts[0]) && parts.length == 6) {
			return prefix + "/bill/" + (namespace == LegislativeNamespace.US_CONGRESS ? "" : parts[3] + "/") + parts[4] + "/" + parts[5];
		}
		if (Legislator.ID_CLASS_PREFIX.equals(parts[0]) && parts.length == 5) return prefix + "/legislator/" + parts[4];
		throw new IllegalArgumentException("Expected a bill or legislator record ID");
	}

	private static LegislativeNamespace namespace(String id) {
		String[] parts = id.split("/");
		return LegislativeNamespace.of(parts[1] + "/" + parts[2]);
	}

	private static int sessionYear(String id) {
		return SessionInfoService.lookupRegularSession(namespace(id), id.split("/")[3]).getEndDate().getYear();
	}

	public static String normalizeBillReference(String text) { return text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", ""); }
	private static String string(Object value) { return value == null ? null : value.toString(); }
	private static String excerpt(String value, int max) { return StringUtils.abbreviate(StringUtils.normalizeSpace(value), max); }
	private static String joinName(String first, String last) { return StringUtils.normalizeSpace(StringUtils.defaultString(first) + " " + StringUtils.defaultString(last)); }
	private static String fullName(LegislatorName name) { return name == null ? null : StringUtils.firstNonBlank(name.getOfficial_full(), joinName(name.getFirst(), name.getLast())); }
}
