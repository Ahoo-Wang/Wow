# wow-models

Shared model helpers for Wow domains, ported from 9.x `wow-models`:

- `me.ahoo.wow.models.common`: capability interfaces (`NameCapable`, `NotBlankNameCapable`, `TitleCapable`,
  `RemarkCapable`, `ReasonCapable`, `QuantityCapable`, `TypeCapable`, `ItemIdCapable`, `CompletedCapable`,
  `TerminatedCapable`, `TenantAwareIdCapable`), `EnumText` and `StatusCapable`.
- `me.ahoo.wow.models.tree`: tree codes (`TreeCoded`, `Info`, `Flat`, `Leaf`), `Trees.toTree` and `ITreeState`.
- `me.ahoo.wow.models.tree.aggregate`: the reusable `Tree` aggregate and its `TreeState`, with the commands and
  events of `me.ahoo.wow.models.tree.command` (`Create`, `Update`, `Delete`, `Move`).

```kotlin
dependencies {
    implementation("me.ahoo.wow:wow-models")
}
```

## A tree aggregate

Subclass `Tree` and `TreeState` with your commands and events; the compiler binds the handlers they inherit:

```kotlin
@AggregateRoot(ownership = Ownership.TENANT)
class Category(state: CategoryState) :
    Tree<CategoryState, CreateCategory, UpdateCategory, DeleteCategory, MoveCategory>(state) {
    override fun maxLevel(): Int = 3
}

class CategoryState(override val id: String) :
    TreeState<FlatCategory, CategoryCreated, CategoryUpdated, CategoryDeleted, CategoryMoved>() {
    override fun Flat.toFlat(): FlatCategory = FlatCategory(name, code, sortId)
}

@AllowCreate
data class CreateCategory(
    @get:NotBlank(message = "A category needs a name.")
    override val name: String,
    override val parentCode: String,
) : Create<CategoryCreated> {
    override fun toEvent(code: String, sortId: Int) = CategoryCreated(name, code, sortId)
}
```

- Annotate the concrete create command `@AllowCreate`: the compiler reads the command's own class.
- Creating a node answers its code under the result key `code`. The code's last segment comes from
  `generateCode(scope)`, by default a global id of the decision without `-`.
- A node has a name: the tree rejects a creation or an update that leaves it blank (`tree.name-blank`), whether or
  not the host validates commands. `Create` declares no Bean Validation constraint on `name`: declare your own on the
  command, as above, for your own message at the edge, or implement `NotBlankNameCapable` for the provider's default.
- A broken rule is a rejection with a `TreeRejections` code (`tree.name-blank`, `tree.parent-not-found`,
  `tree.max-level-exceeded`, `tree.node-not-found`, `tree.node-has-children`, `tree.invalid-move`). The compiler lists only your module's
  `@ErrorCode` constants in its Manifest; declare the ones you want with a status there, with the same literal.
- A `Move` names every child of one parent, each once, in their new order (`tree.invalid-move` otherwise): a child
  left out would keep its sort id, and the tree would keep another order than the one asked for.
- Override `verifyCreate`, `verifyUpdate` or `verifyDelete` to add rules of your domain (they suspend, so they may do
  I/O), and the `...ErrorMessage` functions to change the messages.
