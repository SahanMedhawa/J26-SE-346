import { FormEvent, useRef, useState } from "react";
import { ADR, GeneratedRule, Project, RuleCandidate, RuleGeneration, adrsApi, ruleGenerationApi } from "../../shared/api/client";
import { DarkSelect } from "./ArchitectureRulesPage";
import "./generation.css";

const fields = ["sourceElement", "sourceElementType", "relationshipType", "targetElement", "targetElementType", "decision", "severity", "description"] as const;
const labels = ["Source Element", "Source Element Type", "Relationship Type", "Target Element", "Target Element Type", "Decision", "Severity", "Description"];
const choices: Record<string, string[]> = {
  sourceElementType: ["SERVICE", "DATABASE", "CONTROLLER", "SERVICE_LAYER", "REPOSITORY", "MESSAGE_BROKER", "API_GATEWAY", "EXTERNAL_SYSTEM"],
  targetElementType: ["SERVICE", "DATABASE", "CONTROLLER", "SERVICE_LAYER", "REPOSITORY", "MESSAGE_BROKER", "API_GATEWAY", "EXTERNAL_SYSTEM"],
  relationshipType: ["CALLS", "DEPENDS_ON", "DIRECT_DATABASE_ACCESS", "DATA_ACCESS", "PUBLISHES_TO", "CONSUMES_FROM", "USES_API"],
  decision: ["ALLOWED", "FORBIDDEN", "REQUIRED"], severity: ["HIGH", "MEDIUM", "LOW"],
};
const message = (error: unknown) => error instanceof Error ? error.message : "The request could not be completed.";

export function GenerateRulesModal({ project, adrs, initialAdrId, onClose, onAccepted }: {
  project: Project; adrs: ADR[]; initialAdrId?: string; onClose: () => void; onAccepted: () => Promise<void>;
}) {
  const [adrId, setAdrId] = useState(initialAdrId ?? "");
  const [selected, setSelected] = useState<ADR | undefined>(adrs.find(a => a.id === initialAdrId));
  const [generation, setGeneration] = useState<RuleGeneration | null>(null);
  const [busy, setBusy] = useState(false);
  const guard = useRef(false);
  const [error, setError] = useState("");

  async function generate() {
    if (guard.current || !adrId) return;
    guard.current = true; setBusy(true); setError("");
    try {
      const result = await ruleGenerationApi.generate(project.id, adrId);
      setGeneration(result); setSelected(result.adr);
    } catch (failure) { setError(message(failure)); }
    finally { guard.current = false; setBusy(false); }
  }
  async function select(id: string) {
    setAdrId(id); setGeneration(null); setSelected(undefined); setError("");
    if (!id) return;
    guard.current = true; setBusy(true);
    try { setSelected(await adrsApi.get(project.id, id)); }
    catch (failure) { setError(message(failure)); }
    finally { guard.current = false; setBusy(false); }
  }
  function changed(candidateId: string, update: Partial<RuleCandidate>) {
    setGeneration(current => current && ({ ...current, rules: current.rules.map(c => c.candidateId === candidateId ? { ...c, ...update } : c) }));
  }
  const counts = (status: RuleCandidate["status"]) => generation?.rules.filter(c => c.status === status).length ?? 0;
  return <div className="modal-backdrop"><div className="project-modal generation-modal" role="dialog" aria-modal="true" aria-labelledby="generation-title">
    <div className="modal-header"><h2 id="generation-title">Generate from ADR</h2><button className="modal-close" disabled={busy} onClick={onClose} aria-label="Close generation">x</button></div>
    <div className="adr-form-body">
      <p>Review every AI suggestion. Accepting saves a new rule; structural validation, fidelity review and final architect confirmation still follow the existing workflow.</p>
      <fieldset disabled={busy} className="generation-selection"><label>ADR<DarkSelect ariaLabel="Select ADR for generation" value={adrId} onChange={id => void select(id)} options={[{ value: "", label: "Select ADR" }, ...adrs.map(a => ({ value: a.id, label: `${a.adrId} — ${a.title}` }))]} /></label></fieldset>
      <p>{project.name} · {project.architectureStyles.join(", ")}</p>
      {selected && <details open><summary>{selected.adrId} · {selected.title} · v{selected.version} · {selected.status}</summary><dl className="generation-adr"><dt>Context</dt><dd>{selected.context}</dd><dt>Decision (primary constraint source)</dt><dd>{selected.decision}</dd><dt>Consequences</dt><dd>{selected.consequences}</dd></dl></details>}
      <button className="primary-button" disabled={busy || !selected} onClick={() => void generate()}>{busy ? "Loading…" : generation ? "Refresh / regenerate after ADR changes" : "Generate Rules"}</button>
      {busy && <p role="status"><span className="loading-spinner" /> Loading ADR or generating rules…</p>}
      {error && <p className="form-notice error-notice" role="alert">{error}</p>}
      {generation && <>
        <p role="status">Generated: {generation.rules.length} · Pending: {counts("PENDING")} · Accepted: {counts("ACCEPTED")} · Dismissed: {counts("DISMISSED")}</p>
        <p>Temporary review expires {new Date(generation.expiresAt).toLocaleString()}. Repeated generation for the same ADR revision reopens this review.</p>
        {!generation.rules.length && <p role="status">No rule candidates were generated. Review unresolved constraints or create a rule manually.</p>}
        {generation.rules.map(candidate => <CandidateCard key={candidate.candidateId} candidate={candidate} locked={busy}
          onEdit={rule => changed(candidate.candidateId, { rule })}
          onAccept={async rule => {
            const savedRule = await ruleGenerationApi.accept(project.id, generation.generationId, candidate.candidateId, rule);
            changed(candidate.candidateId, { status: "ACCEPTED", savedRule });
            try { await onAccepted(); } catch { setError("Rule saved. Close this review and refresh the rule list to see it."); }
          }} onDismiss={async () => {
            await ruleGenerationApi.dismiss(project.id, generation.generationId, candidate.candidateId);
            changed(candidate.candidateId, { status: "DISMISSED" });
          }} onBusy={setBusy} />)}
        {!!generation.unresolvedConstraints.length && <section><h3>Constraints requiring manual review</h3>{generation.unresolvedConstraints.map((item, i) => <div className="generation-candidate" key={i}><blockquote>{item.text}</blockquote><p>{item.explanation}</p></div>)}</section>}
      </>}
    </div><div className="modal-actions"><button className="secondary-button" disabled={busy} onClick={onClose}>Close</button></div>
  </div></div>;
}

function CandidateCard({ candidate, locked, onEdit, onAccept, onDismiss, onBusy }: {
  candidate: RuleCandidate; locked: boolean; onEdit: (rule: GeneratedRule) => void;
  onAccept: (rule: GeneratedRule) => Promise<void>; onDismiss: () => Promise<void>; onBusy: (busy: boolean) => void;
}) {
  const [editing, setEditing] = useState(false);
  const [error, setError] = useState("");
  const guard = useRef(false);
  async function action(run: () => Promise<void>) {
    if (guard.current || locked) return;
    guard.current = true; onBusy(true); setError("");
    try { await run(); } catch (failure) { setError(message(failure)); }
    finally { guard.current = false; onBusy(false); }
  }
  function edit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const data = new FormData(event.currentTarget);
    const updated = { ...candidate.rule };
    for (const field of fields) Object.assign(updated, { [field]: String(data.get(field) ?? "") });
    onEdit(updated); setEditing(false); setError("");
  }
  return <article className="generation-candidate"><h3>{candidate.rule.sourceElement} → {candidate.rule.targetElement}</h3><p>{candidate.status}{candidate.savedRule ? ` · ${candidate.savedRule.ruleId}` : ""}</p>
    {editing ? <form className="rule-form" onSubmit={edit}><div className="rule-form-grid">{fields.map((field, i) => <label key={field}>{labels[i]} *{choices[field] ? <select required name={field} defaultValue={candidate.rule[field] ?? ""}><option value="">Select…</option>{choices[field].map(value => <option key={value}>{value}</option>)}</select> : field === "description" ? <textarea required name={field} maxLength={5000} defaultValue={candidate.rule[field]} /> : <input required name={field} maxLength={200} defaultValue={candidate.rule[field] ?? ""} />}</label>)}</div><div className="modal-actions"><button className="secondary-button" type="button" onClick={() => setEditing(false)}>Cancel edit</button><button className="primary-button" type="submit">Apply edits for review</button></div></form>
      : <dl>{fields.map((field, i) => <div key={field}><dt>{labels[i]}</dt><dd>{candidate.rule[field] ?? "Select severity before saving"}</dd></div>)}</dl>}
    <p><strong>Severity suggestion:</strong> {candidate.rule.severityJustification}</p><p><strong>Supporting ADR Decision text:</strong></p><blockquote>{candidate.rule.supportingDecisionText}</blockquote>
    {candidate.status === "PENDING" && !editing && <div className="modal-actions"><button className="secondary-button" disabled={locked} onClick={() => setEditing(true)}>Edit</button><button className="secondary-button" disabled={locked} onClick={() => void action(onDismiss)}>Dismiss</button><button className="primary-button" disabled={locked || !candidate.rule.severity} onClick={() => void action(() => onAccept(candidate.rule))}>Accept &amp; Save</button></div>}
    {error && <p className="form-notice error-notice" role="alert">{error}</p>}
  </article>;
}
