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
package io.trino.gateway.uqp.tenant;

import io.trino.gateway.uqp.config.UqpModels.AccountType;
import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import io.trino.gateway.uqp.config.UqpModels.ServiceAccountMeta;
import io.trino.gateway.uqp.config.UqpModels.TenantMember;
import io.trino.gateway.uqp.config.UqpModels.TenantMemberKind;

import java.util.List;

import static io.trino.gateway.uqp.config.UqpModels.TenantMeta.PUBLIC;

/**
 * Finds the tenant of a submission's account (LLD 11.2), before its resource group is matched:
 * <ul>
 * <li>a service account belongs to the tenant it was registered with;</li>
 * <li>a person belongs to the tenant of their PERSON mapping, which needs no HR answer, else of the deepest department
 * on their deptPath that has a DEPT mapping;</li>
 * <li>everyone else belongs to the public tenant, including a person HR does not know (an empty deptPath) without a
 * PERSON mapping.</li>
 * </ul>
 */
public final class TenantResolver
{
    private TenantResolver() {}

    /**
     * The tenant of the account; never null.
     *
     * @param deptPath the person's departments from the root down, as the identity lookup returned them (empty when HR
     *         does not know the person); not used for a service account
     */
    public static String resolve(AnalyticSnapshot snapshot, String account, AccountType accountType, List<String> deptPath)
    {
        if (account == null || account.isBlank()) {
            return PUBLIC;
        }
        if (accountType == AccountType.SERVICE) {
            ServiceAccountMeta serviceAccount = snapshot.serviceAccounts().get(account);
            return serviceAccount == null ? PUBLIC : serviceAccount.tenant();
        }
        String person = snapshot.tenantMembers().get(new TenantMember(TenantMemberKind.PERSON, account));
        if (person != null) {
            return person;
        }
        if (deptPath != null) {
            for (String dept : deptPath.reversed()) {
                if (dept == null || dept.isBlank()) {
                    continue;
                }
                String tenant = snapshot.tenantMembers().get(new TenantMember(TenantMemberKind.DEPT, dept));
                if (tenant != null) {
                    return tenant;
                }
            }
        }
        return PUBLIC;
    }
}
