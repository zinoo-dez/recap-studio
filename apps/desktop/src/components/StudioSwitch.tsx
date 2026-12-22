interface StudioSwitchProps {
  id: string;
  label: string;
  description?: string;
  checked: boolean;
  onChange: (next: boolean) => void;
}

export function StudioSwitch({
  id,
  label,
  description,
  checked,
  onChange,
}: StudioSwitchProps) {
  return (
    <div className="flex items-center justify-between gap-3 py-1.5">
      <div className="min-w-0">
        <label htmlFor={id} className="block cursor-pointer text-[13px] font-medium text-[var(--text-primary)]">
          {label}
        </label>
        {description && (
          <p className="mt-0.5 text-[11px] text-[var(--text-muted)]">{description}</p>
        )}
      </div>
      <button
        id={id}
        type="button"
        role="switch"
        aria-checked={checked}
        onClick={() => onChange(!checked)}
        className={`relative inline-flex h-5 w-9 shrink-0 cursor-pointer items-center rounded-md border transition-colors focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-[var(--accent)] focus-visible:ring-offset-2 focus-visible:ring-offset-[var(--l1-panel)] ${
          checked
            ? "border-[var(--accent)] bg-[var(--accent)]"
            : "border-[var(--control-border)] bg-[var(--l3-active)]"
        }`}
      >
        <span
          className={`inline-block h-3.5 w-3.5 rounded-[4px] bg-white shadow-sm transition-transform ${
            checked ? "translate-x-[18px]" : "translate-x-[2px]"
          }`}
        />
      </button>
    </div>
  );
}
