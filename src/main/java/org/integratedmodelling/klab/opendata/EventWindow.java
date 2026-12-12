package org.integratedmodelling.klab.opendata;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import org.integratedmodelling.klab.api.knowledge.observation.scale.Scale;
import org.integratedmodelling.klab.api.knowledge.observation.scale.time.Time;

/** UTC half-open interval. A missing bound is left open. */
record EventWindow(Instant start, Instant end) {
  static EventWindow from(Scale scale, String from, String to, Instant now) {
    Instant start = from == null ? null : timestamp(from);
    Instant end = to == null ? null : to.length() == 10
        ? LocalDate.parse(to).plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC) : timestamp(to);
    if (start != null && end != null && !start.isBefore(end))
      throw new IllegalArgumentException("Expected start before end");
    var time = scale == null ? null : scale.getTime();
    boolean finiteReal = time != null && time.getTimeType() == Time.Type.REAL
        && time.getEnd() != null && time.getEnd().getMilliseconds() != Long.MAX_VALUE;
    if (time != null && (time.getTimeType() == Time.Type.PHYSICAL
        || time.getTimeType() == Time.Type.GRID || finiteReal)) {
      if (time.getStart() != null) {
        Instant first = Instant.ofEpochMilli(time.getStart().getMilliseconds());
        if (start == null || first.isAfter(start)) start = first;
      }
      if (time.getEnd() != null && time.getEnd().getMilliseconds() != Long.MAX_VALUE) {
        Instant last = Instant.ofEpochMilli(time.getEnd().getMilliseconds());
        if (end == null || last.isBefore(end)) end = last;
      }
    }
    if (start != null && end == null) end = now;
    return new EventWindow(start, end);
  }

  static Instant timestamp(String value) {
    if (value.length() == 10) return LocalDate.parse(value).atStartOfDay().toInstant(ZoneOffset.UTC);
    try {
      return OffsetDateTime.parse(value).toInstant();
    } catch (DateTimeParseException noOffset) {
      // GDACS publishes its UTC timestamps without an offset.
      return LocalDateTime.parse(value).toInstant(ZoneOffset.UTC);
    }
  }

  boolean empty() {
    return start != null && end != null && !start.isBefore(end);
  }

  boolean overlaps(Instant first, Instant afterLast) {
    return (start == null || afterLast.isAfter(start)) && (end == null || first.isBefore(end));
  }

  static String day(Instant instant) {
    return instant.atOffset(ZoneOffset.UTC).toLocalDate().toString();
  }
}

