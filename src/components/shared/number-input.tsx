import * as React from "react";
import { Input } from "@/components/ui/input";

type NumberInputProps = Omit<React.ComponentProps<"input">, "value" | "onChange" | "type"> & {
  /** undefined means the box is empty. */
  value: number | undefined;
  onChange: (value: number | undefined) => void;
  /** Allow a decimal point (rates); whole numbers only by default (money, counts). */
  allowDecimal?: boolean;
};

/**
 * A number box that can be emptied completely: deleting the last digit leaves
 * it blank instead of putting a 0 back, and it has no browser "step", so
 * values aren't nudged to odd numbers. Only digits (and one "." when
 * allowDecimal) can be typed. Range checks stay in each form's validation.
 */
export function NumberInput({ value, onChange, allowDecimal = false, onBlur, ...props }: NumberInputProps) {
  const [text, setText] = React.useState(() => toText(value));
  const [lastValue, setLastValue] = React.useState(value);

  // Follow changes made from outside (a form reset), but never fight the
  // user's typing: only when the new value differs from what the text means.
  if (value !== lastValue) {
    setLastValue(value);
    if (parse(text, allowDecimal) !== value) setText(toText(value));
  }

  return (
    <Input
      {...props}
      type="text"
      inputMode={allowDecimal ? "decimal" : "numeric"}
      autoComplete="off"
      value={text}
      onChange={(e) => {
        const raw = e.target.value.replace(/[\s,]/g, "");
        const pattern = allowDecimal ? /^\d*\.?\d*$/ : /^\d*$/;
        if (!pattern.test(raw)) return;
        setText(raw);
        onChange(parse(raw, allowDecimal));
      }}
      onBlur={onBlur}
    />
  );
}

function toText(value: number | undefined) {
  return value === undefined || Number.isNaN(value) ? "" : String(value);
}

function parse(text: string, allowDecimal: boolean): number | undefined {
  if (text === "" || text === ".") return undefined;
  const n = allowDecimal ? Number.parseFloat(text) : Number.parseInt(text, 10);
  return Number.isNaN(n) ? undefined : n;
}
