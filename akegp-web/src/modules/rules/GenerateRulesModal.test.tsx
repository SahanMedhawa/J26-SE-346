import { cleanup, render, screen, waitFor, within } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ADR, Project, RuleGeneration, adrsApi, ruleGenerationApi } from "../../shared/api/client";
import { GenerateRulesModal } from "./GenerateRulesModal";

vi.mock("../../shared/api/client", async importOriginal => ({
  ...await importOriginal<typeof import("../../shared/api/client")>(),
  adrsApi: { get: vi.fn() },
  ruleGenerationApi: { generate: vi.fn(), accept: vi.fn(), dismiss: vi.fn() },
}));
const project: Project = { id: "project", name: "HealthMate", description: "", repositoryUrl: "https://github.com/example/project", architectureStyles: ["MICROSERVICES"], registeredAt: "2026-12-01", status: "ACTIVE" };
const adr: ADR = { id: "adr", adrId: "ADR-001", projectId: project.id, title: "Data ownership", context: "Context", decision: "PatientService must not access AppointmentDB.", consequences: "Consequences", status: "ACCEPTED", version: 1, createdAt: "2026-12-01", updatedAt: "2026-12-01", linkedRuleCount: 0, linkedRuleIds: [] };
function result(): RuleGeneration {
  return { generationId: "generation", projectId: project.id, adr, architectureStyles: ["MICROSERVICES"], expiresAt: "2026-12-12", unresolvedConstraints: [{ text: "Access information through an interface", explanation: "Conditional meaning needs manual review" }],
    rules: ["PatientService", "DoctorService"].map((source, i) => ({ candidateId: `c${i}`, status: "PENDING", savedRule: null, rule: { sourceElement: source, sourceElementType: "SERVICE", relationshipType: "DIRECT_DATABASE_ACCESS", targetElement: "AppointmentDB", targetElementType: "DATABASE", decision: "FORBIDDEN", severity: "HIGH", description: "Prevent direct access", severityJustification: "Protect data ownership", supportingDecisionText: adr.decision } })) };
}
function mount(onAccepted = vi.fn().mockResolvedValue(undefined)) {
  render(<GenerateRulesModal project={project} adrs={[adr]} initialAdrId={adr.id} onClose={vi.fn()} onAccepted={onAccepted} />);
  return onAccepted;
}
async function generate() {
  await userEvent.click(screen.getByRole("button", { name: "Generate Rules" }));
  await screen.findByText(/Generated: 2/);
}
afterEach(cleanup);
beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(ruleGenerationApi.generate).mockResolvedValue(result());
  vi.mocked(adrsApi.get).mockResolvedValue(adr);
  vi.mocked(ruleGenerationApi.dismiss).mockResolvedValue(undefined);
  vi.mocked(ruleGenerationApi.accept).mockResolvedValue({ ...result().rules[0].rule, severity: "HIGH", id: "saved", ruleId: "R-001", projectId: project.id, adrId: adr.id, adrDisplayId: adr.adrId, createdAt: "2026-12-11", updatedAt: "2026-12-11" });
});

describe("ADR candidate review", () => {
  it("shows full candidates, evidence, counts and unresolved constraints without saving", async () => {
    mount(); await generate();
    expect(screen.getByText(/Pending: 2/)).toBeTruthy();
    expect(screen.getAllByText("Protect data ownership")).toHaveLength(2);
    expect(screen.getByText("Conditional meaning needs manual review")).toBeTruthy();
    expect(screen.getAllByText("FORBIDDEN")).toHaveLength(2);
    expect(ruleGenerationApi.accept).not.toHaveBeenCalled();
  });
  it("edits locally and saves only after explicit acceptance, then refreshes rules", async () => {
    const refresh = mount(); await generate();
    const card = screen.getByRole("heading", { name: "PatientService → AppointmentDB" }).closest("article")!;
    await userEvent.click(within(card).getByRole("button", { name: "Edit" }));
    const input = within(card).getByLabelText("Source Element *");
    await userEvent.clear(input); await userEvent.type(input, "EditedService");
    await userEvent.click(within(card).getByRole("button", { name: "Apply edits for review" }));
    expect(ruleGenerationApi.accept).not.toHaveBeenCalled();
    await userEvent.click(within(card).getByRole("button", { name: "Accept & Save" }));
    await waitFor(() => expect(refresh).toHaveBeenCalledOnce());
    expect(ruleGenerationApi.accept).toHaveBeenCalledWith(project.id, "generation", "c0", expect.objectContaining({ sourceElement: "EditedService" }));
    expect(screen.getByText(/Accepted: 1/)).toBeTruthy();
    expect(screen.getByText("ACCEPTED · R-001")).toBeTruthy();
  });
  it("dismisses independently without saving", async () => {
    mount(); await generate();
    await userEvent.click(screen.getAllByRole("button", { name: "Dismiss" })[0]);
    await screen.findByText("DISMISSED");
    expect(screen.getByText(/Pending: 1/)).toBeTruthy();
    expect(screen.getByText(/Dismissed: 1/)).toBeTruthy();
    expect(screen.getAllByRole("button", { name: "Accept & Save" })).toHaveLength(1);
    expect(ruleGenerationApi.accept).not.toHaveBeenCalled();
  });
  it("blocks repeated generation and acceptance while requests are pending", async () => {
    let resolveGeneration!: (value: RuleGeneration) => void;
    vi.mocked(ruleGenerationApi.generate).mockImplementation(() => new Promise(resolve => { resolveGeneration = resolve; }));
    mount(); await userEvent.dblClick(screen.getByRole("button", { name: "Generate Rules" }));
    expect(ruleGenerationApi.generate).toHaveBeenCalledOnce();
    resolveGeneration(result()); await screen.findByText(/Generated: 2/);
    let resolveSave!: (value: Awaited<ReturnType<typeof ruleGenerationApi.accept>>) => void;
    const saved = await ruleGenerationApi.accept("fixture", "fixture", "fixture", result().rules[0].rule);
    vi.mocked(ruleGenerationApi.accept).mockClear();
    vi.mocked(ruleGenerationApi.accept).mockImplementation(() => new Promise(resolve => { resolveSave = resolve; }));
    await userEvent.dblClick(screen.getAllByRole("button", { name: "Accept & Save" })[0]);
    expect(ruleGenerationApi.accept).toHaveBeenCalledOnce();
    resolveSave(saved); await screen.findByText("ACCEPTED · R-001");
  });
  it("requires manual severity selection when Gemini has insufficient information", async () => {
    const response = result(); response.rules[0].rule.severity = null;
    vi.mocked(ruleGenerationApi.generate).mockResolvedValue(response);
    mount(); await generate();
    const card = screen.getByRole("heading", { name: "PatientService → AppointmentDB" }).closest("article")!;
    expect((within(card).getByRole("button", { name: "Accept & Save" }) as HTMLButtonElement).disabled).toBe(true);
    await userEvent.click(within(card).getByRole("button", { name: "Edit" }));
    await userEvent.selectOptions(within(card).getByLabelText("Severity *"), "MEDIUM");
    await userEvent.click(within(card).getByRole("button", { name: "Apply edits for review" }));
    expect((within(card).getByRole("button", { name: "Accept & Save" }) as HTMLButtonElement).disabled).toBe(false);
  });
  it("shows empty results and actionable generation failures", async () => {
    const empty = result(); empty.rules = []; empty.unresolvedConstraints = [];
    vi.mocked(ruleGenerationApi.generate).mockResolvedValueOnce(empty).mockRejectedValueOnce(new Error("Gemini rate limit reached"));
    mount(); await userEvent.click(screen.getByRole("button", { name: "Generate Rules" }));
    await screen.findByText(/No rule candidates were generated/);
    await userEvent.click(screen.getByRole("button", { name: "Refresh / regenerate after ADR changes" }));
    expect(await screen.findByRole("alert")).toHaveProperty("textContent", "Gemini rate limit reached");
  });
  it("keeps a stale candidate pending and displays the backend regeneration message", async () => {
    vi.mocked(ruleGenerationApi.accept).mockRejectedValue(new Error("The ADR changed. Generate and review again."));
    mount(); await generate();
    await userEvent.click(screen.getAllByRole("button", { name: "Accept & Save" })[0]);
    expect(await screen.findByRole("alert")).toHaveProperty("textContent", "The ADR changed. Generate and review again.");
    expect(screen.getByText(/Pending: 2/)).toBeTruthy();
  });
});
