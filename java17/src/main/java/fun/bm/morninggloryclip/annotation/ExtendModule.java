package fun.bm.morninggloryclip.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a class as belonging to an extension module slice.
 * <p>
 * Classes annotated with this are introduced by ExtendModule patches, which are applied after
 * all base patches during clip building. At runtime, individual parts can be disabled via
 * {@code -Dmorninggloryclip.disablePart=xxx}, causing their associated secondary patches to be
 * skipped and the jar to be rebuilt from the base (version 1) result.
 *
 * @param module the module identifier (e.g. "carpet", "leaves")
 * @param part   the slice identifier within the module (e.g. "fakeplayer", "replay")
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface ExtendModule {
    String module();

    String part();
}
