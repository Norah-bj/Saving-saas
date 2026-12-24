package rw.ikiminaconnect.member;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import rw.ikiminaconnect.audit.AuditService;
import rw.ikiminaconnect.common.BadRequestException;
import rw.ikiminaconnect.common.ConflictException;

/**
 * Adds many members at once from an Excel sheet (secretary / org admin).
 *
 * <p>Two steps, both through the same code: {@code dryRun=true} checks every
 * row and creates nothing, so the user sees exactly which rows will fail
 * before anything is saved; the real import then creates every valid row and
 * reports the rest. Each member goes through {@link MemberService#create}, so
 * an imported member is identical to one added by hand (same checks, active
 * status, invite link). Rows are independent: one bad row never blocks the
 * others, and uploading the same file again only reports the rows already
 * added as duplicates.</p>
 *
 * <p>Deliberately not {@code @Transactional}: every member is saved in its own
 * transaction by {@code MemberService.create}, so a failure on one row can't
 * roll back the rows already created.</p>
 */
@Service
public class MemberImportService {

    static final int MAX_ROWS = 500;

    private static final Map<String, List<String>> HEADERS = Map.of(
            "fullName", List.of("full name", "name", "names", "member name"),
            "email", List.of("email", "email address", "e-mail"),
            "phone", List.of("phone", "phone number", "telephone", "mobile"),
            "nationalId", List.of("national id", "nationalid", "national id number", "nid"),
            "employeeId", List.of("employee id", "employeeid", "staff id"),
            "department", List.of("department"),
            "position", List.of("position", "job title"),
            "monthlySalaryRwf", List.of("monthly salary", "monthly salary (rwf)", "salary", "salary (rwf)"));

    private static final Map<String, String> FIELD_LABELS = Map.of(
            "fullName", "Full Name",
            "email", "Email",
            "phone", "Phone",
            "nationalId", "National ID",
            "employeeId", "Employee ID",
            "department", "Department",
            "position", "Position",
            "monthlySalaryRwf", "Monthly Salary");

    private final MemberService memberService;
    private final MemberRepository memberRepository;
    private final Validator validator;
    private final AuditService auditService;

    public MemberImportService(
            MemberService memberService, MemberRepository memberRepository, Validator validator,
            AuditService auditService) {
        this.memberService = memberService;
        this.memberRepository = memberRepository;
        this.validator = validator;
        this.auditService = auditService;
    }

    public record RowResult(
            int rowNumber, String fullName, String email, String employeeId,
            String status, String message, String inviteLink, boolean inviteEmailSent) {
    }

    public record ImportResult(boolean dryRun, int total, int succeeded, int failed, List<RowResult> rows) {
    }

    private record ParsedRow(int rowNumber, CreateMemberRequest request, List<String> parseErrors) {
    }

    public ImportResult importFile(
            UUID organizationId, MultipartFile file, boolean dryRun, UUID actorId, String actorName) {
        String name = file.getOriginalFilename() == null ? "" : file.getOriginalFilename().toLowerCase(Locale.ROOT);
        if (!name.endsWith(".xlsx") && !name.endsWith(".xls")) {
            throw new BadRequestException("Please upload an Excel file (.xlsx or .xls).");
        }
        List<ParsedRow> parsed;
        try (InputStream in = file.getInputStream()) {
            parsed = parse(in);
        } catch (IOException e) {
            throw new BadRequestException("Couldn't read this file. Make sure it's a valid, unprotected Excel file.");
        }

        Set<String> seenEmails = new HashSet<>();
        Set<String> seenNationalIds = new HashSet<>();
        Set<String> seenEmployeeIds = new HashSet<>();
        List<RowResult> results = new ArrayList<>();
        int succeeded = 0;

        for (ParsedRow row : parsed) {
            CreateMemberRequest req = row.request();
            List<String> errors = new ArrayList<>(row.parseErrors());
            validator.validate(req).stream()
                    .sorted(Comparator.comparing(v -> v.getPropertyPath().toString()))
                    .map(MemberImportService::describe)
                    .filter(m -> errors.stream().noneMatch(e -> e.startsWith(m.substring(0, m.indexOf(':')))))
                    .forEach(errors::add);

            String emailKey = req.email() == null ? "" : req.email().toLowerCase(Locale.ROOT);
            if (errors.isEmpty()) {
                if (!seenEmails.add(emailKey)) {
                    errors.add("Email appears more than once in this file.");
                }
                if (!seenNationalIds.add(req.nationalId())) {
                    errors.add("National ID appears more than once in this file.");
                }
                if (!seenEmployeeIds.add(req.employeeId().toLowerCase(Locale.ROOT))) {
                    errors.add("Employee ID appears more than once in this file.");
                }
            }
            if (errors.isEmpty()) {
                if (memberRepository.existsByNationalId(req.nationalId())) {
                    errors.add("A user with this national ID already exists.");
                }
                if (memberRepository.existsByEmail(req.email())) {
                    errors.add("Another account already uses this email address.");
                }
                if (memberRepository.existsByOrganizationIdAndEmployeeId(organizationId, req.employeeId())) {
                    errors.add("A member with this employee ID already exists.");
                }
            }

            if (!errors.isEmpty()) {
                results.add(new RowResult(row.rowNumber(), req.fullName(), req.email(), req.employeeId(),
                        "failed", String.join(" ", errors), null, false));
                continue;
            }
            if (dryRun) {
                succeeded++;
                results.add(new RowResult(row.rowNumber(), req.fullName(), req.email(), req.employeeId(),
                        "ready", "Ready to add.", null, false));
                continue;
            }
            try {
                CreateMemberResponse created = memberService.create(organizationId, req, actorId, actorName);
                succeeded++;
                results.add(new RowResult(row.rowNumber(), req.fullName(), req.email(), req.employeeId(),
                        "created", created.inviteEmailSent() ? "Added; invitation emailed." : "Added; share the invite link.",
                        created.inviteLink(), created.inviteEmailSent()));
            } catch (ConflictException | BadRequestException e) {
                results.add(new RowResult(row.rowNumber(), req.fullName(), req.email(), req.employeeId(),
                        "failed", e.getMessage(), null, false));
            } catch (RuntimeException e) {
                results.add(new RowResult(row.rowNumber(), req.fullName(), req.email(), req.employeeId(),
                        "failed", "Couldn't add this member. Check the row and try again.", null, false));
            }
        }

        if (!dryRun && succeeded > 0) {
            auditService.record(organizationId, actorId, actorName,
                    "Imported members from Excel", succeeded + " member(s) from " + file.getOriginalFilename());
        }
        return new ImportResult(dryRun, results.size(), succeeded, results.size() - succeeded, results);
    }

    private static String describe(ConstraintViolation<CreateMemberRequest> v) {
        String field = v.getPropertyPath().toString();
        return FIELD_LABELS.getOrDefault(field, field) + ": " + v.getMessage();
    }

    // ------------------------------------------------------------------ parsing

    private List<ParsedRow> parse(InputStream in) throws IOException {
        try (Workbook workbook = WorkbookFactory.create(in)) {
            Sheet sheet = workbook.getSheetAt(0);
            var it = sheet.iterator();
            if (!it.hasNext()) {
                throw noRows();
            }
            Map<String, Integer> headerIndex = new LinkedHashMap<>();
            for (Cell cell : it.next()) {
                String h = FORMATTER.formatCellValue(cell).trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
                if (!h.isEmpty()) {
                    headerIndex.putIfAbsent(h, cell.getColumnIndex());
                }
            }
            Map<String, Integer> col = new LinkedHashMap<>();
            HEADERS.forEach((field, names) -> names.stream()
                    .filter(headerIndex::containsKey).findFirst()
                    .ifPresent(n -> col.put(field, headerIndex.get(n))));
            List<String> missing = List.of("fullName", "email", "phone", "nationalId", "employeeId").stream()
                    .filter(f -> !col.containsKey(f)).map(FIELD_LABELS::get).toList();
            if (!missing.isEmpty()) {
                throw new BadRequestException("The sheet is missing these columns: " + String.join(", ", missing)
                        + ". Download the template to see the expected columns.");
            }

            List<ParsedRow> rows = new ArrayList<>();
            while (it.hasNext()) {
                Row row = it.next();
                if (isBlank(row)) {
                    continue;
                }
                if (rows.size() >= MAX_ROWS) {
                    throw new BadRequestException("A file can hold at most " + MAX_ROWS
                            + " members. Split it into smaller files.");
                }
                List<String> errors = new ArrayList<>();
                Cell nidCell = cell(row, col.get("nationalId"));
                if (nidCell != null && nidCell.getCellType() == CellType.NUMERIC) {
                    errors.add("National ID: format the National ID column as Text in Excel "
                            + "(Excel changes the last digit of 16-digit numbers), then type it again.");
                }
                String salaryText = text(row, col.get("monthlySalaryRwf")).replace(",", "").replace(" ", "");
                BigDecimal salary = null;
                if (!salaryText.isEmpty()) {
                    try {
                        salary = new BigDecimal(salaryText);
                    } catch (NumberFormatException e) {
                        errors.add("Monthly Salary: enter a number, for example 350000.");
                    }
                }
                CreateMemberRequest request = new CreateMemberRequest(
                        text(row, col.get("nationalId")).replace(" ", ""),
                        text(row, col.get("employeeId")),
                        text(row, col.get("fullName")),
                        text(row, col.get("email")),
                        normalizePhone(text(row, col.get("phone"))),
                        blankToNull(text(row, col.get("department"))),
                        blankToNull(text(row, col.get("position"))),
                        salary);
                rows.add(new ParsedRow(row.getRowNum() + 1, request, errors));
            }
            if (rows.isEmpty()) {
                throw noRows();
            }
            return rows;
        } catch (BadRequestException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new BadRequestException("Couldn't read this file. Make sure it's a valid, unprotected Excel file.");
        }
    }

    private static final DataFormatter FORMATTER = new DataFormatter(Locale.ROOT);

    private static Cell cell(Row row, Integer index) {
        return index == null ? null : row.getCell(index);
    }

    private static String text(Row row, Integer index) {
        Cell c = cell(row, index);
        if (c == null) {
            return "";
        }
        if (c.getCellType() == CellType.NUMERIC) {
            double v = c.getNumericCellValue();
            return v == Math.floor(v) ? String.valueOf((long) v) : String.valueOf(v);
        }
        return FORMATTER.formatCellValue(c).trim();
    }

    /** Excel drops the leading 0 of a phone typed as a number (788123456): put it back. */
    static String normalizePhone(String phone) {
        String p = phone.trim();
        if (p.matches("7\\d{8}")) {
            return "0" + p;
        }
        if (p.matches("2507\\d{8}")) {
            return "+" + p;
        }
        return p;
    }

    private static String blankToNull(String s) {
        return s.isBlank() ? null : s;
    }

    private static boolean isBlank(Row row) {
        for (Cell c : row) {
            if (!FORMATTER.formatCellValue(c).isBlank()) {
                return false;
            }
        }
        return true;
    }

    private static BadRequestException noRows() {
        return new BadRequestException("No members found in the file. Add one member per row under the headers.");
    }
}
