# Shared Kernel Instructions (`:core-shared`)

Pure JVM Kotlin module containing JotInput's Shared Kernel, Published Language DTOs, DMN engine, and in-memory `DomainEventBus`.

## Rules
1. **Zero Android or Context Dependencies**: Never add `android.*`, `androidx.*`, or `com.example.myasr.context.*` dependencies here.
2. **Minimal Surface**: Only place cross-context contracts, value objects, `Judgement`/`Specification`, DMN primitives, and `DomainEvent` types in this module.
3. **Fast Verification**: Run `just test-shared` (`./gradlew :core-shared:test`) for sub-second feedback, plus `just test-contract` for Konsist verification across both `:core-shared` and `:app`.
