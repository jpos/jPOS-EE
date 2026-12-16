/*
 * jPOS Project [http://jpos.org]
 * Copyright (C) 2000-2026 jPOS Software SRL
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.jpos.saf;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.jpos.iso.ISOException;
import org.jpos.iso.ISOMsg;
import org.jpos.iso.ISOResponseListener;
import org.jpos.iso.MUX;
import org.jpos.iso.packager.ISO87APackager;
import org.jpos.space.JESpace;
import org.jpos.space.Space;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SAFTest {
    @Test
    void initServiceCreatesMetricsAccessorWithoutServer() {
        SAF saf = new SAF();
        saf.setName("test-saf");

        saf.initService();

        assertNotNull(saf.getSAFMetrics());
    }

    @Test
    void sendCountsSuccessfulResponses() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        SAF saf = newSAF(registry, new StaticMux(response("0210", "00")));
        SAF.Entry entry = new SAF.Entry(request("0200"));

        SAF.Entry result = invokeSend(saf, entry);

        assertNull(result);
        assertCounter(registry, "jpos.saf.send.success", "saf", "test-saf", "mti", "0200", "rc", "00");
        assertTimer(registry);
    }

    @Test
    void sendCountsRetryResponses() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        SAF saf = newSAF(registry, new StaticMux(response("0210", "91")));
        saf.retryResponseCodes = "91";
        SAF.Entry entry = new SAF.Entry(request("0200"));

        SAF.Entry result = invokeSend(saf, entry);

        assertSame(entry, result);
        assertCounter(registry, "jpos.saf.send.retried", "saf", "test-saf", "mti", "0200", "rc", "91");
        assertTimer(registry);
    }

    @Test
    void sendCountsDiscardedResponsesOutsideValidCodes() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        SAF saf = newSAF(registry, new StaticMux(response("0210", "05")));
        SAF.Entry entry = new SAF.Entry(request("0200"));

        SAF.Entry result = invokeSend(saf, entry);

        assertSame(entry, result);
        assertCounter(registry, "jpos.saf.send.discarded", "saf", "test-saf", "mti", "0200", "reason", "not-in-valid-codes");
        assertTimer(registry);
    }

    @Test
    void sendCountsExpiredMessages() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        SAF saf = newSAF(registry, new StaticMux(null));
        saf.expiration = 1L;
        SAF.Entry entry = new SAF.Entry(request("0200"));
        entry.time = System.currentTimeMillis() - 5_000L;

        SAF.Entry result = invokeSend(saf, entry);

        assertNull(result);
        assertCounter(registry, "jpos.saf.send.expired", "saf", "test-saf", "mti", "0200", "reason", "expired");
    }

    @Test
    void sendCountsMaxRetransmissionMessages() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        SAF saf = newSAF(registry, new StaticMux(null));
        saf.maxRetransmissions = 1;
        SAF.Entry entry = new SAF.Entry(request("0200"));
        entry.count = 2;

        SAF.Entry result = invokeSend(saf, entry);

        assertNull(result);
        assertCounter(registry, "jpos.saf.send.expired", "saf", "test-saf", "mti", "0200", "reason", "max-retransmissions");
    }

    @Test
    void sendCountsBothIgnoreReasonsWhenEntryIsExpiredAndMaxRetransmissionsExceeded() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        SAF saf = newSAF(registry, new StaticMux(null));
        saf.expiration = 1L;
        saf.maxRetransmissions = 1;
        SAF.Entry entry = new SAF.Entry(request("0200"));
        entry.time = System.currentTimeMillis() - 5_000L;
        entry.count = 2;

        SAF.Entry result = invokeSend(saf, entry);

        assertNull(result);
        assertCounter(registry, "jpos.saf.send.expired", "saf", "test-saf", "mti", "0200", "reason", "expired");
        assertCounter(registry, "jpos.saf.send.expired", "saf", "test-saf", "mti", "0200", "reason", "max-retransmissions");
    }

    @Test
    void sendRecordsDurationOnTimeoutAndIsoException() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        SAF timeoutSaf = newSAF(registry, new StaticMux(null));

        SAF.Entry timeoutResult = invokeSend(timeoutSaf, new SAF.Entry(request("0200")));
        assertNotNull(timeoutResult);
        assertEquals(1L, registry.find("jpos.saf.send.duration").timer().count());

        SimpleMeterRegistry exceptionRegistry = new SimpleMeterRegistry();
        SAF exceptionSaf = newSAF(exceptionRegistry, new ThrowingMux());

        SAF.Entry exceptionResult = invokeSend(exceptionSaf, new SAF.Entry(request("0200")));
        assertNotNull(exceptionResult);
        assertEquals(1L, exceptionRegistry.find("jpos.saf.send.duration").timer().count());
    }

    // A persistent space does not restore an ISOMsg that names a packager class
    // (ISOMsg.readPackager rejects it under the default deserialization filter).
    // A message received from a channel carries packagers on the message and on its
    // composite fields, so the SAF must queue a copy without them.
    @Test
    void queuedMessageThatCarriesPackagersCanBeReadBackFromAPersistentSpace(@TempDir Path dir)
      throws Exception
    {
        Space<String, Object> space = new JESpace<>("saf-queue-test", dir.toString());
        try {
            SAF saf = newSAF(new SimpleMeterRegistry(), new StaticMux(null));
            saf.psp = space;
            saf.queue = saf.getName();
            ISOMsg msg = receivedFromAChannel();

            saf.send(msg);

            SAF.Entry stored = (SAF.Entry) space.rdp(saf.queue);
            assertNotNull(stored);
            assertNull(stored.msg.getPackager());
            assertNull(((ISOMsg) stored.msg.getComponent(127)).getPackager());
            assertEquals("0220", stored.msg.getMTI());
            assertEquals("123456", stored.msg.getString(11));
            assertEquals("inner", stored.msg.getString("127.2"));
            assertNotNull(msg.getPackager(), "the caller's message must not change");
            assertNotNull(((ISOMsg) msg.getComponent(127)).getPackager(), "the caller's message must not change");
        } finally {
            close(space);
        }
    }

    // BaseChannel.send sets the channel's packager on the message it sends. When the SAF
    // keeps the entry for another attempt (no response, or a retry response code), it
    // writes the entry back to the space, and that write must not carry the packager.
    // The kept message is a copy, because the channel may still hold the one it was given.
    @Test
    void entryKeptForAnotherAttemptCanBeReadBackFromAPersistentSpace(@TempDir Path dir)
      throws Exception
    {
        Space<String, Object> space = new JESpace<>("saf-head-test", dir.toString());
        try {
            PackagingMux mux = new PackagingMux(null);
            SAF saf = newSAF(new SimpleMeterRegistry(), mux);
            saf.psp = space;
            SAF.Entry entry = new SAF.Entry(request("0220"));

            SAF.Entry kept = invokeSend(saf, entry);
            assertNotSame(mux.sent, kept.msg);
            space.out("test-saf.head", kept);   // what SAF.run() does with an entry it keeps

            SAF.Entry stored = (SAF.Entry) space.rdp("test-saf.head");
            assertNotNull(stored);
            assertNull(stored.msg.getPackager());
            assertEquals("0220", stored.msg.getMTI());
        } finally {
            close(space);
        }
    }

    // The response comes from the channel with the channel's packager. With a
    // response key, the SAF puts it in the space for the caller to read.
    @Test
    void responseLeftForTheCallerCanBeReadBackFromAPersistentSpace(@TempDir Path dir)
      throws Exception
    {
        Space<String, Object> space = new JESpace<>("saf-response-test", dir.toString());
        try {
            ISOMsg response = response("0230", "00");
            ISOMsg composite = new ISOMsg(127);
            composite.set(2, "inner");
            composite.setPackager(new ISO87APackager());
            response.set(composite);
            response.setPackager(new ISO87APackager());
            SAF saf = newSAF(new SimpleMeterRegistry(), new PackagingMux(response));
            saf.psp = space;
            SAF.Entry entry = new SAF.Entry(request("0220"), "test-saf.response", 0L, false);

            assertNull(invokeSend(saf, entry));

            assertNotNull(response.getPackager());
            assertNotNull(composite.getPackager());
            ISOMsg stored = (ISOMsg) space.rdp("test-saf.response");
            assertNotNull(stored);
            assertNull(stored.getPackager());
            assertNull(((ISOMsg) stored.getComponent(127)).getPackager());
            assertEquals("00", stored.getString(39));
            assertEquals("inner", stored.getString("127.2"));
        } finally {
            close(space);
        }
    }

    @Test
    void retryCodeThenApprovalDrainsPersistentQueue(@TempDir Path dir) throws Exception {
        Space<String, Object> space = new JESpace<>("saf-retry-test", dir.toString());
        String threadName = Thread.currentThread().getName();
        try {
            SAF saf = new SAF() {
                int iterations;

                @Override
                public boolean running() {
                    return iterations++ < 2;
                }
            };
            saf.setName("test-saf");
            saf.metrics = new SAFMetrics(new SimpleMeterRegistry(), saf.getName());
            saf.psp = space;
            saf.queue = saf.getName();
            saf.head = saf.queue + ".head";
            saf.delayQueue = saf.queue + ".delayed";
            saf.retryResponseCodes = "91";
            saf.validResponseCodes = "00";
            saf.flagRetransmissions = "";
            ISOMsg retry = response("0230", "91");
            ISOMsg approval = response("0230", "00");
            var mux = new PackagingMux(null) {
                int attempts;

                @Override
                public ISOMsg request(ISOMsg m, long timeout) {
                    assertEquals("123456", m.getString(11));
                    super.request(m, timeout);
                    return ++attempts == 1 ? retry : approval;
                }
            };
            saf.mux = mux;
            saf.send(receivedFromAChannel(), "reply", 0L, false);
            saf.run();

            assertEquals(2, mux.attempts);
            assertEquals("00", ((ISOMsg) space.rdp("reply")).getString(39));
            assertNull(space.rdp(saf.queue));
            assertNull(space.rdp(saf.head));
        } finally {
            Thread.currentThread().setName(threadName);
            close(space);
        }
    }

    // JESpace.close() declares a Berkeley JE exception, and JE is only on the runtime
    // classpath of this module, so the call goes through reflection.
    private static void close(Space<?, ?> space) throws Exception {
        space.getClass().getMethod("close").invoke(space);
    }

    private static ISOMsg receivedFromAChannel() throws ISOException {
        // Any packager class shows the problem; ISO87APackager has a no-argument constructor.
        ISOMsg msg = new ISOMsg("0220");
        msg.set(11, "123456");
        ISOMsg composite = new ISOMsg(127);
        composite.set(2, "inner");
        composite.setPackager(new ISO87APackager());
        msg.set(composite);
        msg.setPackager(new ISO87APackager());
        return msg;
    }

    private static SAF newSAF(SimpleMeterRegistry registry, MUX mux) {
        SAF saf = new SAF();
        saf.setName("test-saf");
        saf.metrics = new SAFMetrics(registry, saf.getName());
        saf.mux = mux;
        saf.validResponseCodes = "00";
        saf.waitForResponse = 1_000L;
        saf.flagRetransmissions = "";
        return saf;
    }

    private static SAF.Entry invokeSend(SAF saf, SAF.Entry entry) throws Exception {
        Method method = SAF.class.getDeclaredMethod("send", SAF.Entry.class);
        method.setAccessible(true);
        try {
            return (SAF.Entry) method.invoke(saf, entry);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex)
                throw ex;
            throw e;
        }
    }

    private static ISOMsg request(String mti) {
        return new ISOMsg(mti);
    }

    private static ISOMsg response(String mti, String rc) throws ISOException {
        ISOMsg response = new ISOMsg(mti);
        response.set(39, rc);
        return response;
    }

    private static void assertCounter(SimpleMeterRegistry registry, String name, String... tags) {
        Counter counter = registry.find(name).tags(tags).counter();
        assertNotNull(counter);
        assertEquals(1.0, counter.count(), 0.0001);
    }

    private static void assertTimer(SimpleMeterRegistry registry) {
        Timer timer = registry.find("jpos.saf.send.duration").tag("saf", "test-saf").timer();
        assertNotNull(timer);
        assertEquals(1L, timer.count());
        assertTrue(timer.totalTime(TimeUnit.NANOSECONDS) >= 0L);
    }

    private static final class StaticMux implements MUX {
        private final ISOMsg response;

        private StaticMux(ISOMsg response) {
            this.response = response;
        }

        @Override
        public ISOMsg request(ISOMsg m, long timeout) {
            return response;
        }

        @Override
        public void request(ISOMsg m, long timeout, ISOResponseListener r, Object handBack) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void send(ISOMsg m) throws IOException, ISOException {
        }

        @Override
        public boolean isConnected() {
            return true;
        }
    }

    // Does to the request what BaseChannel.send does: it sets the channel's packager.
    private static class PackagingMux implements MUX {
        private final ISOMsg response;
        private ISOMsg sent;

        private PackagingMux(ISOMsg response) {
            this.response = response;
        }

        @Override
        public ISOMsg request(ISOMsg m, long timeout) {
            m.setPackager(new ISO87APackager());
            sent = m;
            return response;
        }

        @Override
        public void request(ISOMsg m, long timeout, ISOResponseListener r, Object handBack) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void send(ISOMsg m) throws IOException, ISOException {
        }

        @Override
        public boolean isConnected() {
            return true;
        }
    }

    private static final class ThrowingMux implements MUX {
        @Override
        public ISOMsg request(ISOMsg m, long timeout) throws ISOException {
            throw new ISOException("boom");
        }

        @Override
        public void request(ISOMsg m, long timeout, ISOResponseListener r, Object handBack) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void send(ISOMsg m) throws IOException, ISOException {
        }

        @Override
        public boolean isConnected() {
            return true;
        }
    }
}
