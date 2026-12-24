package rw.ikiminaconnect;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Map;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import rw.ikiminaconnect.support.IntegrationTestBase;

/**
 * Bulk member import from Excel, the admin self-lockout guards, and the
 * relaxed loan rules (5,000 RWF minimum, any 1–12 month period, optional purpose).
 */
class MemberImportAndLoanRulesIntegrationTest extends IntegrationTestBase {

    private static final List<String> HEADERS = List.of(
            "Full Name", "Email", "Phone", "National ID", "Employee ID", "Department", "Position", "Monthly Salary");

    @Test
    void membersAreImportedFromExcelAfterAPreviewThatSavesNothing() throws Exception {
        Org org = registerVerifiedOrg();
        String s = unique();
        String nid1 = "1198" + digits(12);
        byte[] file = workbook(List.of(
                List.of("Jean Bosco " + s, "jb-" + s + "@test.rw", "0783221904", nid1, "EMP-A-" + s, "Finance", "Clerk", "450000"),
                List.of("Claudine " + s, "cl-" + s + "@test.rw", "722615337", "1199" + digits(12), "EMP-B-" + s, "", "", ""),
                // Same email as row 2 of the data: a duplicate within the file.
                List.of("Copy " + s, "jb-" + s + "@test.rw", "0788000111", "1197" + digits(12), "EMP-C-" + s, "", "", ""),
                List.of("Bad Phone " + s, "bp-" + s + "@test.rw", "12345", "1196" + digits(12), "EMP-D-" + s, "", "", "")));

        Response preview = upload("/members/import?dryRun=true", org.adminToken(), "members.xlsx", file);
        assertStatus(preview, 200);
        assertThat(preview.body().get("succeeded").asInt()).isEqualTo(2);
        assertThat(preview.body().get("failed").asInt()).isEqualTo(2);
        assertThat(statuses(preview.body())).containsExactly("ready", "ready", "failed", "failed");
        // Phone typed as a number in Excel loses its leading 0; the import restores it.
        assertThat(memberCount(org)).isEqualTo(1); // only the admin: the preview created nothing

        Response imported = upload("/members/import", org.adminToken(), "members.xlsx", file);
        assertStatus(imported, 200);
        assertThat(statuses(imported.body())).containsExactly("created", "created", "failed", "failed");
        assertThat(imported.body().get("rows").get(0).get("inviteLink").asText()).contains("token=");
        assertThat(memberCount(org)).isEqualTo(3);

        // Uploading the same file again adds nothing: those rows are now duplicates.
        Response again = upload("/members/import", org.adminToken(), "members.xlsx", file);
        assertThat(again.body().get("succeeded").asInt()).isZero();
        assertThat(memberCount(org)).isEqualTo(3);

        // Wrong columns and wrong roles are refused.
        Response wrongColumns = upload("/members/import", org.adminToken(), "x.xlsx",
                workbookWithHeaders(List.of("Name", "Email"), List.of(List.of("A", "a@test.rw"))));
        assertThat(wrongColumns.status()).isEqualTo(400);
        Member plain = createMember(org, "Plain " + s);
        assertThat(upload("/members/import", plain.token(), "members.xlsx", file).status()).isEqualTo(403);
        assertThat(nid1).hasSize(16);
    }

    @Test
    void anAdminCannotSuspendThemselvesOrDropTheirOwnAdminRole() throws Exception {
        Org org = registerVerifiedOrg();
        Response suspendSelf = postJson("/members/" + org.adminId() + "/status", org.adminToken(),
                Map.of("status", "suspended"));
        assertThat(suspendSelf.status()).isEqualTo(409);

        Response demoteSelf = putJson("/members/" + org.adminId() + "/roles", org.adminToken(),
                Map.of("roles", List.of("member", "secretary")));
        assertThat(demoteSelf.status()).isEqualTo(409);

        // Suspending someone else still works.
        Member other = createMember(org, "Other");
        assertStatus(postJson("/members/" + other.id() + "/status", org.adminToken(), Map.of("status", "suspended")), 200);
    }

    @Test
    void loansAcceptSmallAmountsAnyPeriodUpToTwelveMonthsAndNoPurpose() throws Exception {
        Org org = registerVerifiedOrg();
        assertStatus(patchJson("/organizations/" + org.id() + "/loan-policy", org.adminToken(), Map.of(
                "loanInterestRate", 0.05,
                "loanInsuranceRate", 0.01,
                "minMonthsBeforeEligible", 0,
                "allowedRepaymentPeriods", List.of(3, 6, 12))), 200);
        Member borrower = createMember(org, "Borrower");
        assertStatus(postJson("/members/" + borrower.id() + "/savings/voluntary", borrower.token(),
                Map.of("amountRwf", 20000, "source", "cash")), 201);

        assertThat(postJson("/loans", borrower.token(), Map.of("amount", 4000, "periodMonths", 3)).status())
                .isEqualTo(400);
        assertThat(postJson("/loans", borrower.token(), Map.of("amount", 5000, "periodMonths", 13)).status())
                .isEqualTo(400);

        Response loan = postJson("/loans", borrower.token(), Map.of("amount", 5000, "periodMonths", 7));
        assertStatus(loan, 201);
        assertThat(loan.body().get("purpose").asText()).isEqualTo("Personal loan");
        assertThat(loan.body().get("periodMonths").asInt()).isEqualTo(7);
    }

    // ------------------------------------------------------------------ helpers

    private int memberCount(Org org) throws Exception {
        return getJson("/members?size=200", org.adminToken()).body().get("content").size();
    }

    private static List<String> statuses(JsonNode result) {
        return java.util.stream.StreamSupport.stream(result.get("rows").spliterator(), false)
                .map(r -> r.get("status").asText()).toList();
    }

    private static byte[] workbook(List<List<String>> rows) throws Exception {
        return workbookWithHeaders(HEADERS, rows);
    }

    /** Phone column cells that are all digits are written as numbers, like Excel does when typed. */
    private static byte[] workbookWithHeaders(List<String> headers, List<List<String>> rows) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("Members");
            Row head = sheet.createRow(0);
            for (int i = 0; i < headers.size(); i++) {
                head.createCell(i).setCellValue(headers.get(i));
            }
            for (int r = 0; r < rows.size(); r++) {
                Row row = sheet.createRow(r + 1);
                List<String> values = rows.get(r);
                for (int c = 0; c < values.size(); c++) {
                    String v = values.get(c);
                    if ("Phone".equals(headers.get(c)) && v.matches("\\d{9}")) {
                        row.createCell(c).setCellValue(Double.parseDouble(v));
                    } else {
                        row.createCell(c).setCellValue(v);
                    }
                }
            }
            wb.write(out);
            return out.toByteArray();
        }
    }
}
