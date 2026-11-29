package org.rx.core;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.matcher.ElementMatchers;
import net.bytebuddy.utility.JavaModule;
import org.rx.core.trace.AsyncTraceBridge;

import java.lang.instrument.Instrumentation;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Separated ByteBuddy Advice + installer binder that references {@link AsyncTraceBridge}
 * ONLY AFTER {@link AsyncTraceAgent} has injected {@code AsyncTraceBridge} into the bootstrap ClassLoader.
 */
final class AsyncTraceAdvices {
    private AsyncTraceAdvices() {
    }

    static void bindHookAndState(boolean enableCf, boolean enableFj) {
        if (AsyncTraceBridge.class.getClassLoader() != null) {
            throw new IllegalStateException("AsyncTraceBridge was loaded by non-bootstrap ClassLoader: "
                    + AsyncTraceBridge.class.getClassLoader());
        }
        if (AsyncTraceBridge.hook == null) {
            AsyncTraceBridge.hook = new AsyncTraceBridge.Hook() {
                @Override
                public String capture() {
                    return AsyncTrace.capture();
                }

                @Override
                public Object attach(String traceId) {
                    return AsyncTrace.attach(traceId);
                }

                @Override
                public void restore(Object scope) {
                    AsyncTrace.restore((AsyncTrace.Scope) scope);
                }
            };
        }
        if (enableCf) {
            AsyncTraceBridge.cfEnabled = true;
        }
        if (enableFj) {
            AsyncTraceBridge.fjEnabled = true;
        }
    }

    static void setCfEnabled(boolean enabled) {
        AsyncTraceBridge.cfEnabled = enabled;
    }

    static void setFjEnabled(boolean enabled) {
        AsyncTraceBridge.fjEnabled = enabled;
    }

    static boolean isCfEnabled() {
        return AsyncTraceBridge.cfEnabled;
    }

    static boolean isFjEnabled() {
        return AsyncTraceBridge.fjEnabled;
    }

    static int trackedForkJoinTaskCount() {
        return AsyncTraceBridge.trackedTaskCountForTest();
    }

    // ===== JDK 8 CompletableFuture 15-method funnel Advices =====

    public static final class SupplierArg1Advice {
        @Advice.OnMethodEnter
        public static void enter(@Advice.Argument(value = 1, readOnly = false) Supplier<?> fn) {
            fn = AsyncTraceBridge.wrapSupplier(fn);
        }
    }

    public static final class RunnableArg1Advice {
        @Advice.OnMethodEnter
        public static void enter(@Advice.Argument(value = 1, readOnly = false) Runnable fn) {
            fn = AsyncTraceBridge.wrapRunnable(fn);
        }
    }

    public static final class FunctionArg1Advice {
        @Advice.OnMethodEnter
        public static void enter(@Advice.Argument(value = 1, readOnly = false) Function<?, ?> fn) {
            fn = AsyncTraceBridge.wrapFunction(fn);
        }
    }

    public static final class ConsumerArg1Advice {
        @Advice.OnMethodEnter
        public static void enter(@Advice.Argument(value = 1, readOnly = false) Consumer<?> fn) {
            fn = AsyncTraceBridge.wrapConsumer(fn);
        }
    }

    public static final class BiConsumerArg1Advice {
        @Advice.OnMethodEnter
        public static void enter(@Advice.Argument(value = 1, readOnly = false) BiConsumer<?, ?> fn) {
            fn = AsyncTraceBridge.wrapBiConsumer(fn);
        }
    }

    public static final class BiFunctionArg1Advice {
        @Advice.OnMethodEnter
        public static void enter(@Advice.Argument(value = 1, readOnly = false) BiFunction<?, ?, ?> fn) {
            fn = AsyncTraceBridge.wrapBiFunction(fn);
        }
    }

    public static final class FunctionArg0Advice {
        @Advice.OnMethodEnter
        public static void enter(@Advice.Argument(value = 0, readOnly = false) Function<?, ?> fn) {
            fn = AsyncTraceBridge.wrapFunction(fn);
        }
    }

    public static final class BiFunctionArg2Advice {
        @Advice.OnMethodEnter
        public static void enter(@Advice.Argument(value = 2, readOnly = false) BiFunction<?, ?, ?> fn) {
            fn = AsyncTraceBridge.wrapBiFunction(fn);
        }
    }

    public static final class BiConsumerArg2Advice {
        @Advice.OnMethodEnter
        public static void enter(@Advice.Argument(value = 2, readOnly = false) BiConsumer<?, ?> fn) {
            fn = AsyncTraceBridge.wrapBiConsumer(fn);
        }
    }

    public static final class RunnableArg2Advice {
        @Advice.OnMethodEnter
        public static void enter(@Advice.Argument(value = 2, readOnly = false) Runnable fn) {
            fn = AsyncTraceBridge.wrapRunnable(fn);
        }
    }

    public static final class FunctionArg2Advice {
        @Advice.OnMethodEnter
        public static void enter(@Advice.Argument(value = 2, readOnly = false) Function<?, ?> fn) {
            fn = AsyncTraceBridge.wrapFunction(fn);
        }
    }

    public static final class ConsumerArg2Advice {
        @Advice.OnMethodEnter
        public static void enter(@Advice.Argument(value = 2, readOnly = false) Consumer<?> fn) {
            fn = AsyncTraceBridge.wrapConsumer(fn);
        }
    }

    // ===== JDK 8 ForkJoinPool / ForkJoinTask Advices =====

    public static final class ForkJoinExternalPushAdvice {
        @Advice.OnMethodEnter
        public static void enter(@Advice.Argument(0) ForkJoinTask<?> task) {
            AsyncTraceBridge.captureTask(task);
        }
    }

    public static final class ForkJoinForkAdvice {
        @Advice.OnMethodEnter
        public static void enter(@Advice.This ForkJoinTask<?> self) {
            AsyncTraceBridge.captureTask(self);
        }
    }

    public static final class ForkJoinDoExecAdvice {
        @Advice.OnMethodEnter
        public static Object enter(@Advice.This ForkJoinTask<?> self) {
            return AsyncTraceBridge.attachTask(self);
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void exit(@Advice.Enter Object scope) {
            AsyncTraceBridge.restoreTask(scope);
        }
    }

    public static final class ForkJoinReinitializeAdvice {
        @Advice.OnMethodEnter
        public static void enter(@Advice.This ForkJoinTask<?> self) {
            AsyncTraceBridge.clearTask(self);
        }
    }

    public static final class ForkJoinCancelAdvice {
        @Advice.OnMethodExit
        public static void exit(@Advice.This ForkJoinTask<?> self) {
            if (self.isDone()) {
                AsyncTraceBridge.clearTask(self);
            }
        }
    }

    // ===== Verified transformation installers =====

    static final class TransformResult {
        final boolean transformed;
        final int matchedMethods;
        final Throwable error;

        TransformResult(boolean transformed, int matchedMethods, Throwable error) {
            this.transformed = transformed;
            this.matchedMethods = matchedMethods;
            this.error = error;
        }
    }

    static TransformResult installCompletableFutureTransformer(Instrumentation instrumentation) {
        final AtomicBoolean transformed = new AtomicBoolean();
        final AtomicInteger matchedMethodCount = new AtomicInteger();
        final AtomicReference<Throwable> errorRef = new AtomicReference<>();

        new AgentBuilder.Default()
                .disableClassFormatChanges()
                .with(new ByteBuddy().with(Implementation.Context.Disabled.Factory.INSTANCE))
                .with(AgentBuilder.InitializationStrategy.NoOp.INSTANCE)
                .with(AgentBuilder.RedefinitionStrategy.REDEFINITION)
                .with(AgentBuilder.TypeStrategy.Default.REDEFINE)
                .ignore(ElementMatchers.nameStartsWith("net.bytebuddy.")
                        .or(ElementMatchers.nameStartsWith("org.rx.core.trace.")))
                .with(new AgentBuilder.Listener.Adapter() {
                    @Override
                    public void onTransformation(TypeDescription typeDescription, ClassLoader classLoader,
                                                 JavaModule module, boolean loaded, DynamicType dynamicType) {
                        if ("java.util.concurrent.CompletableFuture".equals(typeDescription.getName())) {
                            transformed.set(true);
                        }
                    }

                    @Override
                    public void onError(String typeName, ClassLoader classLoader, JavaModule module,
                                        boolean loaded, Throwable throwable) {
                        if ("java.util.concurrent.CompletableFuture".equals(typeName)) {
                            errorRef.compareAndSet(null, throwable);
                        }
                    }
                })
                .type(ElementMatchers.named("java.util.concurrent.CompletableFuture"))
                .transform((builder, typeDescription, classLoader, javaModule, protectionDomain) -> {
                    int matched = countMatchedCfMethods(typeDescription);
                    matchedMethodCount.set(matched);
                    return builder
                            .visit(Advice.to(SupplierArg1Advice.class).on(
                                    ElementMatchers.named("asyncSupplyStage").and(ElementMatchers.takesArguments(2))))
                            .visit(Advice.to(RunnableArg1Advice.class).on(
                                    ElementMatchers.namedOneOf("asyncRunStage", "uniRunStage").and(ElementMatchers.takesArguments(2))))
                            .visit(Advice.to(FunctionArg1Advice.class).on(
                                    ElementMatchers.namedOneOf("uniApplyStage", "uniComposeStage").and(ElementMatchers.takesArguments(2))))
                            .visit(Advice.to(ConsumerArg1Advice.class).on(
                                    ElementMatchers.named("uniAcceptStage").and(ElementMatchers.takesArguments(2))))
                            .visit(Advice.to(BiConsumerArg1Advice.class).on(
                                    ElementMatchers.named("uniWhenCompleteStage").and(ElementMatchers.takesArguments(2))))
                            .visit(Advice.to(BiFunctionArg1Advice.class).on(
                                    ElementMatchers.named("uniHandleStage").and(ElementMatchers.takesArguments(2))))
                            .visit(Advice.to(FunctionArg0Advice.class).on(
                                    ElementMatchers.named("uniExceptionallyStage").and(ElementMatchers.takesArguments(1))))
                            .visit(Advice.to(BiFunctionArg2Advice.class).on(
                                    ElementMatchers.named("biApplyStage").and(ElementMatchers.takesArguments(3))))
                            .visit(Advice.to(BiConsumerArg2Advice.class).on(
                                    ElementMatchers.named("biAcceptStage").and(ElementMatchers.takesArguments(3))))
                            .visit(Advice.to(RunnableArg2Advice.class).on(
                                    ElementMatchers.namedOneOf("biRunStage", "orRunStage").and(ElementMatchers.takesArguments(3))))
                            .visit(Advice.to(FunctionArg2Advice.class).on(
                                    ElementMatchers.named("orApplyStage").and(ElementMatchers.takesArguments(3))))
                            .visit(Advice.to(ConsumerArg2Advice.class).on(
                                    ElementMatchers.named("orAcceptStage").and(ElementMatchers.takesArguments(3))));
                })
                .installOn(instrumentation);

        return new TransformResult(transformed.get(), matchedMethodCount.get(), errorRef.get());
    }

    private static int countMatchedCfMethods(TypeDescription td) {
        int count = 0;
        for (MethodDescription.InDefinedShape m : td.getDeclaredMethods()) {
            String n = m.getName();
            int pc = m.getParameters().size();
            if (("asyncSupplyStage".equals(n) && pc == 2)
                    || (("asyncRunStage".equals(n) || "uniRunStage".equals(n)) && pc == 2)
                    || (("uniApplyStage".equals(n) || "uniComposeStage".equals(n)) && pc == 2)
                    || ("uniAcceptStage".equals(n) && pc == 2)
                    || ("uniWhenCompleteStage".equals(n) && pc == 2)
                    || ("uniHandleStage".equals(n) && pc == 2)
                    || ("uniExceptionallyStage".equals(n) && pc == 1)
                    || ("biApplyStage".equals(n) && pc == 3)
                    || ("biAcceptStage".equals(n) && pc == 3)
                    || (("biRunStage".equals(n) || "orRunStage".equals(n)) && pc == 3)
                    || ("orApplyStage".equals(n) && pc == 3)
                    || ("orAcceptStage".equals(n) && pc == 3)) {
                count++;
            }
        }
        return count;
    }

    static TransformResult installForkJoinTransformer(Instrumentation instrumentation) {
        final AtomicBoolean poolTransformed = new AtomicBoolean();
        final AtomicBoolean taskTransformed = new AtomicBoolean();
        final AtomicInteger matchedMethods = new AtomicInteger();
        final AtomicReference<Throwable> errorRef = new AtomicReference<>();

        new AgentBuilder.Default()
                .disableClassFormatChanges()
                .with(new ByteBuddy().with(Implementation.Context.Disabled.Factory.INSTANCE))
                .with(AgentBuilder.InitializationStrategy.NoOp.INSTANCE)
                .with(AgentBuilder.RedefinitionStrategy.REDEFINITION)
                .with(AgentBuilder.TypeStrategy.Default.REDEFINE)
                .ignore(ElementMatchers.nameStartsWith("net.bytebuddy.")
                        .or(ElementMatchers.nameStartsWith("org.rx.core.trace.")))
                .with(new AgentBuilder.Listener.Adapter() {
                    @Override
                    public void onTransformation(TypeDescription typeDescription, ClassLoader classLoader,
                                                 JavaModule module, boolean loaded, DynamicType dynamicType) {
                        if ("java.util.concurrent.ForkJoinPool".equals(typeDescription.getName())) {
                            poolTransformed.set(true);
                        } else if ("java.util.concurrent.ForkJoinTask".equals(typeDescription.getName())) {
                            taskTransformed.set(true);
                        }
                    }

                    @Override
                    public void onError(String typeName, ClassLoader classLoader, JavaModule module,
                                        boolean loaded, Throwable throwable) {
                        if ("java.util.concurrent.ForkJoinPool".equals(typeName)
                                || "java.util.concurrent.ForkJoinTask".equals(typeName)) {
                            errorRef.compareAndSet(null, throwable);
                        }
                    }
                })
                .type(ElementMatchers.named("java.util.concurrent.ForkJoinPool"))
                .transform((builder, typeDescription, classLoader, javaModule, protectionDomain) -> {
                    for (MethodDescription.InDefinedShape m : typeDescription.getDeclaredMethods()) {
                        if ("externalPush".equals(m.getName()) && m.getParameters().size() == 1) {
                            matchedMethods.incrementAndGet();
                        }
                    }
                    return builder.visit(Advice.to(ForkJoinExternalPushAdvice.class).on(
                            ElementMatchers.named("externalPush").and(ElementMatchers.takesArguments(1))));
                })
                .type(ElementMatchers.named("java.util.concurrent.ForkJoinTask"))
                .transform((builder, typeDescription, classLoader, javaModule, protectionDomain) -> {
                    for (MethodDescription.InDefinedShape m : typeDescription.getDeclaredMethods()) {
                        if ((("fork".equals(m.getName()) || "doExec".equals(m.getName()) || "reinitialize".equals(m.getName()))
                                && m.getParameters().isEmpty())
                                || ("cancel".equals(m.getName()) && m.getParameters().size() == 1)) {
                            matchedMethods.incrementAndGet();
                        }
                    }
                    return builder
                            .visit(Advice.to(ForkJoinForkAdvice.class).on(
                                    ElementMatchers.named("fork").and(ElementMatchers.takesArguments(0))))
                            .visit(Advice.to(ForkJoinDoExecAdvice.class).on(
                                    ElementMatchers.named("doExec").and(ElementMatchers.takesArguments(0))))
                            .visit(Advice.to(ForkJoinReinitializeAdvice.class).on(
                                    ElementMatchers.named("reinitialize").and(ElementMatchers.takesArguments(0))))
                            .visit(Advice.to(ForkJoinCancelAdvice.class).on(
                                    ElementMatchers.named("cancel").and(ElementMatchers.takesArguments(1))));
                })
                .installOn(instrumentation);

        return new TransformResult(poolTransformed.get() && taskTransformed.get(), matchedMethods.get(), errorRef.get());
    }
}
