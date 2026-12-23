/*
 * Copyright 2026 Thiago Gonzaga
 *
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
package dev.thiagogonzaga.thrillhousebot.nativeimage;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import io.quarkus.runtime.annotations.RegisterForReflection;
import java.io.IOException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.IntersectionType;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.ElementFilter;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;

/**
 * The project's types that sources hand to Jackson where Quarkus cannot see them. Quarkus registers
 * for reflection what a REST method declares as its return or body type. It registers nothing for a
 * value behind a {@code Response}, an {@code Object} or an {@code ObjectMapper} call.
 *
 * <p>The compiler gives the static type of every argument, so a new type is found without being
 * listed anywhere. Two kinds of call count:
 *
 * <ul>
 *   <li>a call to {@code Response}, to its builder or to Jackson: every project type in the types
 *       of its arguments, generic ones and {@code X.class} included;
 *   <li>a value put in a collection whose element type names no project type, such as a {@code
 *       Map<String, Object>}. Wherever that collection goes, nobody can see what it holds.
 * </ul>
 *
 * <p>From each of those types the scan goes on to what Jackson reads from it: record components,
 * getters, public fields, its superclass and, for a sealed type, the permitted subclasses.
 *
 * <p>It does not follow values, so it misses a type that is gone from the static type before one of
 * those calls:
 *
 * <ul>
 *   <li>a variable, parameter or method result declared as {@code Object}, {@code List<?>} or a
 *       type variable, such as the {@code Class<T>} of {@code TruncatedResponseSalvager};
 *   <li>a value a stream collector or a constructor puts in a collection of {@code Object};
 *   <li>a subclass of a type that is not sealed;
 *   <li>a type of a library.
 * </ul>
 */
final class JsonBoundTypes extends TreePathScanner<Void, Void> {

  private static final String OURS = "dev.thiagogonzaga.";

  /** Where the names of the classes start whose methods hand their arguments to Jackson. */
  private static final List<String> JSON_CALLS =
      List.of("jakarta.ws.rs.core.Response", "tools.jackson.", "io.vertx.core.json.");

  /** The methods of {@code java.util} that store their arguments in a collection. */
  private static final Set<String> STORING_CALLS =
      Set.of(
          "of",
          "ofEntries",
          "entry",
          "asList",
          "put",
          "putIfAbsent",
          "putAll",
          "add",
          "addAll",
          "singletonMap",
          "singletonList");

  private final Trees trees;

  /** Whether each type found is registered for reflection, by its name in the source. */
  private final Map<String, Boolean> found = new TreeMap<>();

  private JsonBoundTypes(Trees trees) {
    this.trees = trees;
  }

  /**
   * The types found in {@code sources}, each with whether it is registered for reflection.
   *
   * @throws IllegalArgumentException when the sources do not compile, since types would be missing
   */
  static Map<String, Boolean> in(List<JavaFileObject> sources) throws IOException {
    var problems = new DiagnosticCollector<JavaFileObject>();
    var options = List.of("-proc:none", "-classpath", System.getProperty("java.class.path"));
    var task =
        (JavacTask)
            ToolProvider.getSystemJavaCompiler()
                .getTask(null, null, problems, options, null, sources);
    var units = task.parse();
    task.analyze();
    var errors =
        problems.getDiagnostics().stream()
            .filter(problem -> problem.getKind() == Diagnostic.Kind.ERROR)
            .toList();
    if (!errors.isEmpty()) {
      throw new IllegalArgumentException("the sources do not compile: " + errors);
    }
    var scan = new JsonBoundTypes(Trees.instance(task));
    scan.scan(units, null);
    return scan.found;
  }

  @Override
  public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
    if (trees.getElement(getCurrentPath()) instanceof ExecutableElement method) {
      var owner = ((TypeElement) method.getEnclosingElement()).getQualifiedName().toString();
      if (JSON_CALLS.stream().anyMatch(owner::startsWith)) {
        call.getArguments().forEach(argument -> oursIn(typeOf(argument)).forEach(this::bind));
      } else if (owner.startsWith("java.util.")
          && STORING_CALLS.contains(method.getSimpleName().toString())) {
        bindHidden(call);
      }
    }
    return super.visitMethodInvocation(call, unused);
  }

  /** Binds the project types of the arguments whose parameter names none. */
  private void bindHidden(MethodInvocationTree call) {
    var parameters = ((ExecutableType) typeOf(call.getMethodSelect())).getParameterTypes();
    var arguments = call.getArguments();
    for (var i = 0; i < arguments.size(); i++) {
      // The last parameter can stand for several arguments.
      var parameter = parameters.get(Math.min(i, parameters.size() - 1));
      if (oursIn(parameter).isEmpty()) {
        oursIn(typeOf(arguments.get(i))).forEach(this::bind);
      }
    }
  }

  private TypeMirror typeOf(Tree tree) {
    return trees.getTypeMirror(new TreePath(getCurrentPath(), tree));
  }

  private void bind(TypeElement type) {
    if (found.putIfAbsent(type.getQualifiedName().toString(), isRegistered(type)) == null) {
      Stream.of(
              propertiesOf(type),
              Stream.of(type.getSuperclass()),
              type.getPermittedSubclasses().stream())
          .flatMap(types -> types)
          .flatMap(next -> oursIn(next).stream())
          .forEach(this::bind);
    }
  }

  /** The types of what Jackson reads from {@code type}. An enum is written as its name. */
  private static Stream<TypeMirror> propertiesOf(TypeElement type) {
    if (type.getKind() == ElementKind.ENUM) {
      return Stream.empty();
    }
    var members = type.getEnclosedElements();
    var fields =
        ElementFilter.fieldsIn(members).stream()
            .filter(field -> isPublicMember(field) || type.getKind() == ElementKind.RECORD);
    var getters =
        ElementFilter.methodsIn(members).stream()
            .filter(method -> isPublicMember(method) && method.getParameters().isEmpty())
            .filter(method -> method.getSimpleName().toString().matches("(get|is)\\p{Lu}.*"));
    return Stream.concat(
        fields.filter(JsonBoundTypes::isRead).map(Element::asType),
        getters.filter(JsonBoundTypes::isRead).map(ExecutableElement::getReturnType));
  }

  private static boolean isPublicMember(Element member) {
    return member.getModifiers().contains(Modifier.PUBLIC);
  }

  private static boolean isRead(Element member) {
    return !member.getModifiers().contains(Modifier.STATIC)
        && member.getAnnotation(JsonIgnore.class) == null;
  }

  /** The annotation also registers the classes declared inside the one that carries it. */
  private static boolean isRegistered(TypeElement type) {
    if (type.getAnnotation(RegisterForReflection.class) != null) {
      return true;
    }
    for (var around = type.getEnclosingElement();
        around instanceof TypeElement;
        around = around.getEnclosingElement()) {
      var registration = around.getAnnotation(RegisterForReflection.class);
      if (registration != null && !registration.ignoreNested()) {
        return true;
      }
    }
    return false;
  }

  /** The project's types that {@code type} names, as itself or in its type arguments. */
  private static Set<TypeElement> oursIn(TypeMirror type) {
    var ours = new LinkedHashSet<TypeElement>();
    collect(type, ours);
    return ours;
  }

  private static void collect(TypeMirror type, Set<TypeElement> ours) {
    switch (type) {
      case ArrayType array -> collect(array.getComponentType(), ours);
      case IntersectionType all -> all.getBounds().forEach(bound -> collect(bound, ours));
      case WildcardType wildcard ->
          Stream.of(wildcard.getExtendsBound(), wildcard.getSuperBound())
              .filter(Objects::nonNull)
              .forEach(bound -> collect(bound, ours));
      case DeclaredType declared -> {
        var element = (TypeElement) declared.asElement();
        if (element.getQualifiedName().isEmpty()) {
          // An anonymous class, such as a TypeReference: what it extends names the type.
          collect(element.getSuperclass(), ours);
        } else if (element.getQualifiedName().toString().startsWith(OURS)) {
          ours.add(element);
        }
        declared.getTypeArguments().forEach(argument -> collect(argument, ours));
      }
      default -> {
        // A primitive, null, or a type variable, which names no type here.
      }
    }
  }
}
