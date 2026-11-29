/*
 * Copyright (C) 2022 - 2025 Elytrium
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package net.elytrium.limboauth.socialaddon;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;

/** Reports a recurring outage without logging credentials or upstream response bodies. */
final class StaffGroupSyncLog {

  private static final Duration REPORT_INTERVAL = Duration.ofMinutes(5);
  private static final int MAX_CAUSE_DEPTH = 8;

  private final Logger logger;
  private final Clock clock;
  private String previous = "";
  private Instant nextReport = Instant.MIN;
  private long failures;

  StaffGroupSyncLog(Logger logger, Clock clock) {
    this.logger = logger;
    this.clock = clock;
  }

  void failed(String stage, RuntimeException failure) {
    this.failures++;
    String reason = reason(failure);
    String signature = stage + ":" + reason;
    Instant now = this.clock.instant();
    if (!signature.equals(this.previous) || !now.isBefore(this.nextReport)) {
      this.logger.warn("Staff group synchronization failed: stage={} reason={} failed_attempts={}",
          stage, reason, this.failures, sanitized(failure));
      this.previous = signature;
      this.nextReport = now.plus(REPORT_INTERVAL);
    }
  }

  void recovered() {
    if (this.failures == 0) {
      return;
    }
    this.logger.info("Staff group synchronization recovered: failed_attempts={}", this.failures);
    this.failures = 0;
    this.previous = "";
    this.nextReport = Instant.MIN;
  }

  static String reason(Throwable failure) {
    Throwable current = failure;
    for (int depth = 0; depth < MAX_CAUSE_DEPTH; depth++) {
      if (current instanceof IdentityRequestException request) {
        return request.reason();
      }
      Throwable cause = current.getCause();
      if (cause == null || cause == current) {
        break;
      }
      current = cause;
    }
    return current.getClass().getSimpleName();
  }

  static Throwable sanitized(Throwable failure) {
    return sanitized(failure, 0);
  }

  private static Throwable sanitized(Throwable failure, int depth) {
    // Parser and network exception messages can embed response bodies, tokens or URLs.
    var safe = new IllegalStateException(failure.getClass().getName());
    safe.setStackTrace(failure.getStackTrace());
    Throwable cause = failure.getCause();
    if (cause != null && cause != failure && depth + 1 < MAX_CAUSE_DEPTH) {
      safe.initCause(sanitized(cause, depth + 1));
    }
    return safe;
  }
}
