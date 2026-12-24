import * as React from "react";
import * as XLSX from "xlsx";
import { Check, Copy, Download, FileSpreadsheet, Loader2, Upload } from "lucide-react";
import { Button } from "@/components/ui/button";
import { Badge } from "@/components/ui/badge";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import { Table, TableBody, TableCell, TableHead, TableHeader, TableRow } from "@/components/ui/table";
import { useImportMembers, type MemberImportResult, type MemberImportRow } from "@/lib/api/members";
import { ApiError } from "@/lib/api/client";

const HEADERS = ["Full Name", "Email", "Phone", "National ID", "Employee ID", "Department", "Position", "Monthly Salary"];
/** Columns Excel would otherwise turn into numbers (losing leading zeros or the last ID digit). */
const TEXT_COLUMNS = [2, 3, 4];
const TEMPLATE_ROWS = 300;

/**
 * Builds the template in the browser. Sheet 1 holds only the headers, with the
 * phone and ID columns pre-formatted as Text, so an untouched template can
 * never import a sample member. Instructions and an example live on sheet 2.
 */
function downloadTemplate() {
  const members = XLSX.utils.aoa_to_sheet([HEADERS]);
  for (let r = 1; r <= TEMPLATE_ROWS; r++) {
    for (const c of TEXT_COLUMNS) {
      members[XLSX.utils.encode_cell({ r, c })] = { t: "s", v: "", z: "@" };
    }
  }
  members["!ref"] = XLSX.utils.encode_range({ s: { r: 0, c: 0 }, e: { r: TEMPLATE_ROWS, c: HEADERS.length - 1 } });
  members["!cols"] = [{ wch: 26 }, { wch: 28 }, { wch: 14 }, { wch: 20 }, { wch: 14 }, { wch: 16 }, { wch: 16 }, { wch: 15 }];

  const help = XLSX.utils.aoa_to_sheet([
    ["How to fill in the Members sheet"],
    [""],
    ["One member per row, under the headers. Don't rename or remove the headers."],
    ["Required: Full Name, Email, Phone, National ID, Employee ID."],
    ["Optional: Department, Position, Monthly Salary (RWF, numbers only)."],
    ["Phone: a Rwandan mobile number such as 0788123456."],
    ["National ID: exactly 16 digits. Keep the column formatted as Text, or Excel changes the last digit."],
    ["Each email, National ID and Employee ID must be unique."],
    ["Every member added gets an invitation to set their own password."],
    [""],
    ["Example (do not copy into the Members sheet):"],
    HEADERS,
    ["Jean Bosco Habimana", "jbosco@example.com", "0783221904", "1198780045612309", "EMP-2041", "Finance", "Clerk", 450000],
  ]);
  help["!cols"] = [{ wch: 26 }, { wch: 28 }, { wch: 14 }, { wch: 20 }, { wch: 14 }, { wch: 16 }, { wch: 16 }, { wch: 15 }];

  const wb = XLSX.utils.book_new();
  XLSX.utils.book_append_sheet(wb, members, "Members");
  XLSX.utils.book_append_sheet(wb, help, "Instructions");
  XLSX.writeFile(wb, "members_import_template.xlsx");
}

const STATUS_BADGE: Record<MemberImportRow["status"], { label: string; variant: "default" | "secondary" | "destructive" }> = {
  ready: { label: "Ready", variant: "secondary" },
  created: { label: "Added", variant: "default" },
  failed: { label: "Problem", variant: "destructive" },
};

export function MemberImportDialog({ open, onOpenChange }: { open: boolean; onOpenChange: (open: boolean) => void }) {
  const importMembers = useImportMembers();
  const [file, setFile] = React.useState<File | null>(null);
  const [result, setResult] = React.useState<MemberImportResult | null>(null);
  const [copied, setCopied] = React.useState<string | null>(null);
  const inputRef = React.useRef<HTMLInputElement>(null);

  function reset() {
    setFile(null);
    setResult(null);
    setCopied(null);
    importMembers.reset();
    if (inputRef.current) inputRef.current.value = "";
  }

  function close() {
    reset();
    onOpenChange(false);
  }

  function run(dryRun: boolean) {
    if (!file) return;
    importMembers.mutate({ file, dryRun }, { onSuccess: setResult });
  }

  async function copy(text: string, key: string) {
    try {
      await navigator.clipboard.writeText(text);
      setCopied(key);
      setTimeout(() => setCopied((c) => (c === key ? null : c)), 2000);
    } catch {
      /* clipboard blocked: the link is still visible to copy by hand */
    }
  }

  const imported = result && !result.dryRun;
  const linksToShare = imported ? result.rows.filter((r) => r.status === "created" && !r.inviteEmailSent && r.inviteLink) : [];

  return (
    <Dialog open={open} onOpenChange={(o) => (o ? onOpenChange(true) : close())}>
      <DialogContent className="sm:max-w-3xl">
        <DialogHeader>
          <DialogTitle>Import members from Excel</DialogTitle>
          <DialogDescription>
            Add many members at once. The file is checked first and nothing is saved until you confirm.
          </DialogDescription>
        </DialogHeader>

        {!result && (
          <div className="flex flex-col gap-4 text-sm">
            <div className="flex flex-col gap-2 rounded-lg border p-3">
              <p className="font-medium">1. Get the template</p>
              <p className="text-muted-foreground">
                Columns: Full Name, Email, Phone, National ID, Employee ID, and optionally Department,
                Position and Monthly Salary. The template explains each column.
              </p>
              <Button type="button" variant="outline" size="sm" className="w-fit" onClick={downloadTemplate}>
                <Download className="size-3.5" /> Download template
              </Button>
            </div>
            <div className="flex flex-col gap-2 rounded-lg border p-3">
              <p className="font-medium">2. Choose the filled-in file</p>
              <input
                ref={inputRef}
                type="file"
                accept=".xlsx,.xls"
                className="text-sm file:mr-3 file:rounded-md file:border file:bg-transparent file:px-3 file:py-1 file:text-sm"
                onChange={(e) => {
                  setFile(e.target.files?.[0] ?? null);
                  importMembers.reset();
                }}
              />
            </div>
          </div>
        )}

        {result && (
          <div className="flex flex-col gap-3">
            <p className="text-sm">
              {result.dryRun ? (
                <>
                  <span className="font-medium">{result.succeeded}</span> of {result.total} rows are ready to add.
                  {result.failed > 0 && (
                    <> <span className="font-medium text-destructive">{result.failed}</span> need fixing; they will be skipped, or fix them in the file and check it again.</>
                  )}
                </>
              ) : (
                <>
                  <span className="font-medium">{result.succeeded}</span> member{result.succeeded === 1 ? "" : "s"} added.
                  {result.failed > 0 && <> {result.failed} row{result.failed === 1 ? " was" : "s were"} skipped.</>}
                </>
              )}
            </p>
            <div className="max-h-80 overflow-auto rounded-lg border">
              <Table>
                <TableHeader>
                  <TableRow>
                    <TableHead className="w-12">Row</TableHead>
                    <TableHead>Name</TableHead>
                    <TableHead>Employee ID</TableHead>
                    <TableHead>Status</TableHead>
                    <TableHead>Details</TableHead>
                  </TableRow>
                </TableHeader>
                <TableBody>
                  {result.rows.map((r) => (
                    <TableRow key={r.rowNumber}>
                      <TableCell>{r.rowNumber}</TableCell>
                      <TableCell>
                        <div className="font-medium">{r.fullName || "—"}</div>
                        <div className="text-xs text-muted-foreground">{r.email}</div>
                      </TableCell>
                      <TableCell>{r.employeeId || "—"}</TableCell>
                      <TableCell>
                        <Badge variant={STATUS_BADGE[r.status].variant}>{STATUS_BADGE[r.status].label}</Badge>
                      </TableCell>
                      <TableCell className="max-w-72 text-xs whitespace-normal">
                        {r.message}
                        {r.status === "created" && !r.inviteEmailSent && r.inviteLink && (
                          <Button
                            variant="link"
                            size="sm"
                            className="h-auto px-1 text-xs"
                            onClick={() => copy(r.inviteLink!, String(r.rowNumber))}
                          >
                            {copied === String(r.rowNumber) ? "Copied" : "Copy link"}
                          </Button>
                        )}
                      </TableCell>
                    </TableRow>
                  ))}
                </TableBody>
              </Table>
            </div>
            {linksToShare.length > 0 && (
              <p className="text-xs text-muted-foreground">
                {linksToShare.length} invitation{linksToShare.length === 1 ? "" : "s"} couldn&apos;t be emailed. Copy the links and
                send them to the members (for example by WhatsApp or SMS).
              </p>
            )}
          </div>
        )}

        {importMembers.isError && (
          <p className="text-sm text-destructive">
            {importMembers.error instanceof ApiError ? importMembers.error.message : "Something went wrong."}
          </p>
        )}

        <DialogFooter>
          {!result && (
            <>
              <Button variant="outline" onClick={close}>Cancel</Button>
              <Button onClick={() => run(true)} disabled={!file || importMembers.isPending}>
                {importMembers.isPending ? <Loader2 className="size-4 animate-spin" /> : <FileSpreadsheet className="size-4" />}
                Check file
              </Button>
            </>
          )}
          {result?.dryRun && (
            <>
              <Button variant="outline" onClick={reset} disabled={importMembers.isPending}>Choose another file</Button>
              <Button onClick={() => run(false)} disabled={result.succeeded === 0 || importMembers.isPending}>
                {importMembers.isPending ? <Loader2 className="size-4 animate-spin" /> : <Upload className="size-4" />}
                Add {result.succeeded} member{result.succeeded === 1 ? "" : "s"}
              </Button>
            </>
          )}
          {imported && (
            <>
              {linksToShare.length > 0 && (
                <Button
                  variant="outline"
                  onClick={() => copy(linksToShare.map((r) => `${r.fullName}: ${r.inviteLink}`).join("\n"), "all")}
                >
                  {copied === "all" ? <Check className="size-4" /> : <Copy className="size-4" />} Copy all invite links
                </Button>
              )}
              <Button onClick={close}>Done</Button>
            </>
          )}
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
