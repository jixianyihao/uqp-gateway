/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.trino.gateway.uqp.routing;

import org.junit.jupiter.api.Test;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.exceptions.JedisConnectionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TestAdapterOwnerReader
{
    @Test
    void onlySuccessfulRegistrationsAreCachedAndAnOutageDoesNotBlockTheNextLookup()
    {
        JedisPool pool = mock(JedisPool.class);
        Jedis jedis = mock(Jedis.class);
        when(pool.getResource()).thenReturn(jedis);
        String boot = "ab".repeat(16);
        String id = "20261201_000000_00001_uqpa" + boot + "cd".repeat(16) + "zdbag1z";
        String key = "uqp:adapter-owner:" + id;
        when(jedis.get(key)).thenReturn(null, "wrong-registration", boot);
        try (AdapterOwnerReader reader = new AdapterOwnerReader(pool)) {
            assertThat(reader.registeredBoot(id, boot)).isNull();
            assertThat(reader.registeredBoot(id, boot)).isEqualTo("wrong-registration");
            assertThat(reader.registeredBoot(id, boot)).isEqualTo(boot);
            assertThat(reader.registeredBoot(id, boot)).isEqualTo(boot);
            verify(jedis, times(3)).get(key);
            when(pool.getResource()).thenThrow(new JedisConnectionException("test outage"));
            assertThat(reader.registeredBoot("different-query", boot)).isNull();
            assertThat(reader.registeredBoot("another-query", boot)).isNull();
            assertThat(reader.registeredBoot(id, boot)).isEqualTo(boot);
            verify(pool, times(4)).getResource();
        }
        verify(pool).close();
    }
}
