package us.poliscore.service.openai;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class PoliscoreRecordLookupTest {
	@Test
	void buildsSessionSpecificCongressAndStatePageUrls() {
		assertEquals("https://poliscore.us/2026/bill/hr/11413", PoliscoreRecordLookup.poliscoreUrl("BIL/us/congress/119/hr/11413"));
		assertEquals("https://poliscore.us/2026/legislator/O000176", PoliscoreRecordLookup.poliscoreUrl("LEG/us/congress/119/O000176"));
		assertEquals("https://poliscore.us/2026/az/bill/2235/sb/1001", PoliscoreRecordLookup.poliscoreUrl("BIL/us/az/2235/sb/1001"));
		assertEquals("https://poliscore.us/2026/az/legislator/21903", PoliscoreRecordLookup.poliscoreUrl("LEG/us/az/2235/21903"));
	}
}
