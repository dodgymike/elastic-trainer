/** One figure with its label; the label is read first, the figure shows large above it. Use inside a `<dl class="tiles">`. */
export function StatTile({ label, value }: { label: string; value: string | number }) {
  return (
    <div class="tile">
      <dt class="tile-label">{label}</dt>
      <dd class="tile-value stat">{value}</dd>
    </div>
  );
}
