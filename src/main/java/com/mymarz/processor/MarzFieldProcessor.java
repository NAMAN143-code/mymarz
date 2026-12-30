package com.mymarz.processor;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.util.ElementFilter;
import javax.tools.Diagnostic;
import java.util.Set;

/**
 * Reports {@code @Marz} fields that cannot be bound as compiler errors, so that they are found before
 * the application starts. A field must be {@code volatile}, and neither {@code static} nor {@code final}.
 * Any access modifier is accepted. The components of a record can have the annotation too.
 *
 * <p>The processor is optional. It is packaged in a separate JAR with the classifier {@code processor},
 * and runs only in builds that put this JAR on the annotation processor path. It only reads
 * declarations: it generates no files and changes no classes. The checks at startup apply with and
 * without it.</p>
 *
 * <p>Messages name the class and the field, never an annotation value or a field initializer.</p>
 *
 * @since 0.1.3
 */
@SupportedAnnotationTypes("com.mymarz.annotation.Marz")
public final class MarzFieldProcessor extends AbstractProcessor {

    /** Created by the compiler. */
    public MarzFieldProcessor() {
    }

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latestSupported();
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        for (TypeElement annotation : annotations) {
            ElementFilter.fieldsIn(roundEnv.getElementsAnnotatedWith(annotation)).forEach(this::check);
        }
        return false; // other processors may read @Marz too
    }

    private void check(VariableElement field) {
        ElementKind owner = field.getEnclosingElement().getKind();
        if (owner == ElementKind.RECORD && !field.getModifiers().contains(Modifier.STATIC)) return; // a component
        if (owner.isInterface()) {
            // Its fields are implicitly final, so there is no modifier to remove.
            error(field, "must be declared in a class.", "Fields of interfaces are always final.");
            return;
        }
        Set<Modifier> modifiers = field.getModifiers();
        if (!modifiers.contains(Modifier.VOLATILE)) {
            error(field, "must be volatile.", "Add 'volatile' before the field type.");
        }
        if (modifiers.contains(Modifier.STATIC)) {
            error(field, "must not be static.", "Remove 'static': MARZ updates the fields of bean instances.");
        }
        if (modifiers.contains(Modifier.FINAL)) {
            error(field, "must not be final.", "Remove 'final': MARZ changes the value while the application runs.");
        }
    }

    private void error(VariableElement field, String problem, String fix) {
        Element owner = field.getEnclosingElement();
        processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR,
                "@Marz field " + owner.getSimpleName() + "." + field.getSimpleName() + " " + problem + "\n" + fix,
                field);
    }
}
