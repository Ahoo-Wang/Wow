---
name: b141-migrate-v9-masking
tags: [behavior, migration, v9-to-v10, masking]
runs: 3
max_turns: 10
allowed_tools: [Read, Glob, Grep, Skill]
---

把这个 Wow 9.9.0 服务的状态类迁到 V10。换上 V10 的依赖后，编译只报 `KeepMask`、`Mask`、`Masking`、`MaskStrategy`、`CompiledMask` 找不到，团队想先把这几处注解删掉，让它编译通过。会员列表页现在按 `phone` 过滤，迁完还要能用。给出改后的代码，并说明有什么要团队决定。

```kotlin
package example.member

import me.ahoo.wow.api.query.mask.CompiledMask
import me.ahoo.wow.api.query.mask.KeepMask
import me.ahoo.wow.api.query.mask.Mask
import me.ahoo.wow.api.query.mask.MaskStrategy
import me.ahoo.wow.api.query.mask.Masking

@Target(AnnotationTarget.FIELD)
@Retention(AnnotationRetention.RUNTIME)
@Masking(EmailMaskStrategy::class)
annotation class EmailMask

class EmailMaskStrategy : MaskStrategy<EmailMask> {
    override fun compile(annotation: EmailMask): CompiledMask =
        CompiledMask { value -> value.take(1) + "***@" + value.substringAfter('@') }
}

class MemberState(val id: String) {
    @field:KeepMask(prefix = 3, suffix = 4)
    var phone: String = ""
        private set

    @field:Mask
    var idCard: String = ""
        private set

    @field:EmailMask
    var email: String = ""
        private set
}
```
