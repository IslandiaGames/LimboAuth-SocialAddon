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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.Logger;

class StaffGroupSyncLogTest {

  private static final String FORMAT = "Staff group synchronization failed: stage={} reason={} failed_attempts={}";

  @Test
  void reports_first_changed_and_periodic_failures_without_logging_every_retry() {
    var logger = mock(Logger.class);
    var clock = mock(Clock.class);
    var now = Instant.parse("2026-11-29T16:00:00Z");
    when(clock.instant()).thenReturn(now);
    var log = new StaffGroupSyncLog(logger, clock);
    var failure = new IdentityRequestException("groups", "http_403");
    log.failed("fetch", failure);
    log.failed("fetch", failure);
    when(clock.instant()).thenReturn(now.plusSeconds(299));
    log.failed("fetch", failure);
    verify(logger, times(1)).warn(eq(FORMAT), any(Object[].class));
    when(clock.instant()).thenReturn(now.plusSeconds(300));
    log.failed("fetch", failure);
    log.failed("fetch", new IdentityRequestException("groups", "http_503"));
    log.failed("apply", new IllegalStateException("secret response"));
    var messages = ArgumentCaptor.forClass(Object[].class);
    verify(logger, times(4)).warn(eq(FORMAT), messages.capture());
    assertThat(messages.getAllValues()).extracting(arguments -> arguments[1])
        .containsExactly("http_403", "http_403", "http_503", "IllegalStateException");
    assertThat(messages.getAllValues()).extracting(arguments -> arguments[2]).containsExactly(1L, 4L, 5L, 6L);
  }

  @Test
  void reports_recovery_once_and_reports_a_new_outage_immediately() {
    var logger = mock(Logger.class);
    var clock = Clock.fixed(Instant.parse("2026-11-29T16:00:00Z"), ZoneOffset.UTC);
    var log = new StaffGroupSyncLog(logger, clock);
    log.recovered();
    verify(logger, never()).info(eq("Staff group synchronization recovered: failed_attempts={}"), anyLong());
    var failure = new IdentityRequestException("groups", "http_503");
    log.failed("fetch", failure);
    log.failed("fetch", failure);
    log.recovered();
    log.recovered();
    verify(logger, times(1)).info("Staff group synchronization recovered: failed_attempts={}", 2L);
    log.failed("fetch", failure);
    verify(logger, times(2)).warn(eq(FORMAT), any(Object[].class));
  }

  @Test
  void retains_stack_locations_and_cause_types_without_response_messages_or_suppressed_secrets() {
    var logger = mock(Logger.class);
    var clock = Clock.fixed(Instant.parse("2026-11-29T16:00:00Z"), ZoneOffset.UTC);
    var log = new StaffGroupSyncLog(logger, clock);
    var network = new IOException("https://private.test/?token=upstream-secret");
    var failure = new IdentityRequestException("groups", "io_IOException", network);
    failure.addSuppressed(new IllegalStateException("Bearer service-secret"));
    log.failed("fetch", failure);
    var messages = ArgumentCaptor.forClass(Object[].class);
    verify(logger).warn(eq(FORMAT), messages.capture());
    Throwable safe = (Throwable) messages.getValue()[3];
    var output = new StringWriter();
    safe.printStackTrace(new PrintWriter(output));
    assertThat(output.toString()).contains("IdentityRequestException", "IOException", "StaffGroupSyncLogTest")
        .doesNotContain("upstream-secret", "service-secret", "private.test", "Bearer");
    assertThat(safe.getStackTrace()).containsExactly(failure.getStackTrace());
    assertThat(safe.getCause().getStackTrace()).containsExactly(network.getStackTrace());
    assertThat(messages.getValue()[1]).isEqualTo("io_IOException");
  }
}
