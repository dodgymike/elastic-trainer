// Local calendar dates and ISO-8601 weeks in an IANA time zone, independent of the host's zone.

const DAY_MS = 86_400_000;
const formatters = new Map<string, Intl.DateTimeFormat>();

function formatterFor(timeZone: string): Intl.DateTimeFormat {
  let f = formatters.get(timeZone);
  if (!f) {
    f = new Intl.DateTimeFormat("en-US-u-ca-gregory-nu-latn", {
      timeZone,
      year: "numeric",
      month: "numeric",
      day: "numeric",
    });
    formatters.set(timeZone, f);
  }
  return f;
}

export interface LocalDate {
  year: number;
  month: number; // 1..12
  day: number; // 1..31
}

/** The calendar date of `epochMs` in `timeZone`. Throws RangeError for an unknown zone. */
export function localDateOf(epochMs: number, timeZone: string): LocalDate {
  let year = 0;
  let month = 0;
  let day = 0;
  for (const p of formatterFor(timeZone).formatToParts(epochMs)) {
    if (p.type === "year") year = Number(p.value);
    else if (p.type === "month") month = Number(p.value);
    else if (p.type === "day") day = Number(p.value);
  }
  return { year, month, day };
}

/** Days since 1970-01-01 for a civil date (proleptic Gregorian, UTC arithmetic only). */
export function civilDayNumber(d: LocalDate): number {
  const t = new Date(0);
  t.setUTCFullYear(d.year, d.month - 1, d.day); // unlike Date.UTC, keeps years 0..99 as written
  return Math.round(t.getTime() / DAY_MS);
}

function pad(n: number, width: number): string {
  const s = String(Math.abs(n)).padStart(width, "0");
  return n < 0 ? `-${s}` : s;
}

function dateStringOfDay(dayNumber: number): string {
  const d = new Date(dayNumber * DAY_MS);
  return `${pad(d.getUTCFullYear(), 4)}-${pad(d.getUTCMonth() + 1, 2)}-${pad(d.getUTCDate(), 2)}`;
}

export interface IsoWeek {
  /** ISO week key, e.g. "2026-W53". */
  key: string;
  isoYear: number;
  week: number; // 1..53
  /** Local Monday of the week, "YYYY-MM-DD". */
  monday: string;
  /** Consecutive weeks differ by exactly 1; use for streaks and gap filling. */
  index: number;
}

/** The ISO week containing a civil day number (days since 1970-01-01). */
export function isoWeekOfDay(dayNumber: number): IsoWeek {
  const weekday = (((dayNumber + 3) % 7) + 7) % 7; // 0 = Monday (1970-01-01 was a Thursday)
  const mondayDay = dayNumber - weekday;
  const thursday = new Date((mondayDay + 3) * DAY_MS);
  const isoYear = thursday.getUTCFullYear();
  const jan1 = new Date(0);
  jan1.setUTCFullYear(isoYear, 0, 1);
  const week = Math.floor((mondayDay + 3 - Math.round(jan1.getTime() / DAY_MS)) / 7) + 1;
  return {
    key: `${pad(isoYear, 4)}-W${pad(week, 2)}`,
    isoYear,
    week,
    monday: dateStringOfDay(mondayDay),
    index: (mondayDay - 4) / 7, // 1970-01-05 was the first Monday
  };
}

/** The ISO week containing `epochMs` in `timeZone`. */
export function isoWeekOf(epochMs: number, timeZone: string): IsoWeek {
  return isoWeekOfDay(civilDayNumber(localDateOf(epochMs, timeZone)));
}

/** The ISO week for a week index from IsoWeek.index. */
export function isoWeekOfIndex(index: number): IsoWeek {
  return isoWeekOfDay(index * 7 + 4);
}
