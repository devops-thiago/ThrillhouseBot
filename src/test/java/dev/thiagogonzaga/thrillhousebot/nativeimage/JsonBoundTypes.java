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
import com.sun.source.tree.CaseTree;
import com.sun.source.tree.ConditionalExpressionTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.SwitchExpressionTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TypeCastTree;
import com.sun.source.tree.YieldTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import io.quarkus.runtime.annotations.RegisterForReflection;
import java.io.IOException;
import java.util.HashSet;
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
import javax.lang.model.element.NestingKind;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.ExecutableType;
import javax.lang.model.type.IntersectionType;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.ElementFilter;
import javax.lang.model.util.Elements;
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
 *   <li>a call of, or a reference to, a method of {@code Response}, its builder or Jackson: every
 *       project type in the types of its arguments, generic ones and {@code X.class} included;
 *   <li>a call of {@link #STORING_CALLS} on a collection whose element type names no project type
 *       and can hold a JSON value, such as a {@code Map<String, Object>}. Whether that collection
 *       reaches JSON is not known.
 * </ul>
 *
 * <p>From each of those types the scan goes on to its record components, public getters, public
 * fields, superclass and permitted subclasses.
 *
 * <p>This is a guard, not a proof. It does not follow values, so it misses:
 *
 * <ul>
 *   <li>what is declared as {@code Object}, {@code List<?>} or a type variable, such as the {@code
 *       Class<T>} of {@code TruncatedResponseSalvager};
 *   <li>a value stored by anything but a call of {@link #STORING_CALLS}: another method, a method
 *       reference, a constructor, a stream collector, the result of a lambda;
 *   <li>a type bound only through an interface's default getter, a setter, {@code @JsonCreator},
 *       {@code @JsonValue} or a {@code @JsonProperty} field that is not public;
 *   <li>a subclass of a type that is not sealed, and a type of a library;
 *   <li>a method reference passed as a functional interface without type arguments.
 * </ul>
 *
 * <p>It does not read {@code targets} and {@code classNames} of {@code @RegisterForReflection}, so
 * it reports a type registered only that way.
 */
final class JsonBoundTypes extends TreePathScanner<Void, Void> {

  private static final String OURS = "dev.thiagogonzaga.";

  /** Where the names of the classes start whose methods hand their arguments to Jackson. */
  private static final List<String> JSON_CALLS =
      List.of("jakarta.ws.rs.core.Response", "tools.jackson.", "io.vertx.core.json.");

  /** The methods of {@code java.util} read for the values they store in a collection. */
  private static final Set<String> STORING_CALLS =
      Set.of(
          ("of ofEntries entry copyOf asList put putIfAbsent putAll putFirst putLast replace merge"
                  + " add addAll addFirst addLast set push offer offerFirst offerLast"
                  + " singleton singletonMap singletonList")
              .split(" "));

  /** The interfaces a JSON value can be held as; behind another one it is taken for no value. */
  private static final String VALUE_INTERFACES =
      "java\\.(util\\.[A-Z].*|io\\.Serializable|lang\\.(Comparable|Iterable|constant\\..*))";

  private final Trees trees;
  private final Elements elements;

  /** Whether each type found is registered for reflection, by its binary name. */
  private final Map<String, Boolean> found = new TreeMap<>();

  private JsonBoundTypes(JavacTask task) {
    this.trees = Trees.instance(task);
    this.elements = task.getElements();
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
    var scan = new JsonBoundTypes(task);
    scan.scan(units, null);
    return scan.found;
  }

  @Override
  public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
    var method = trees.getElement(getCurrentPath());
    if (handsToJson(method)) {
      call.getArguments().forEach(this::bindIn);
    } else if (ownerOf(method).startsWith("java.util.")
        && STORING_CALLS.contains(method.getSimpleName().toString())) {
      bindHidden(call);
    }
    return super.visitMethodInvocation(call, unused);
  }

  /** A method reference has no argument to read, but its target type names what it is given. */
  @Override
  public Void visitMemberReference(MemberReferenceTree reference, Void unused) {
    if (handsToJson(trees.getElement(getCurrentPath()))) {
      ((DeclaredType) typeOf(reference)).getTypeArguments().forEach(this::bindIn);
    }
    return super.visitMemberReference(reference, unused);
  }

  private static boolean handsToJson(Element method) {
    return JSON_CALLS.stream().anyMatch(ownerOf(method)::startsWith);
  }

  private static String ownerOf(Element method) {
    return method == null ? "" : method.getEnclosingElement().toString();
  }

  /** Binds the project types of the arguments that a collection takes and does not name. */
  private void bindHidden(MethodInvocationTree call) {
    var parameters = ((ExecutableType) typeOf(call.getMethodSelect())).getParameterTypes();
    var arguments = call.getArguments();
    // Collections.addAll infers its parameters from the values; the collection comes first.
    var intoFirst = ownerOf(trees.getElement(getCurrentPath())).equals("java.util.Collections");
    for (var i = 0; i < arguments.size(); i++) {
      // The last parameter can stand for several arguments.
      var slot =
          intoFirst
              ? typeOf(arguments.getFirst())
              : parameters.get(Math.min(i, parameters.size() - 1));
      if (namedIn(slot).stream().allMatch(this::mayHoldAValue)) {
        bindIn(arguments.get(i));
      }
    }
  }

  /** Whether a collection whose element type names {@code named} can hide a JSON value. */
  private boolean mayHoldAValue(TypeElement named) {
    return !isOurs(named)
        && (!named.getKind().isInterface() || named.toString().matches(VALUE_INTERFACES));
  }

  /**
   * Binds the project types that {@code value} names, and those of an expression whose value it
   * passes on: the compiler may type the whole by its target, such as {@code Object}.
   */
  private void bindIn(ExpressionTree value) {
    bindIn(typeOf(value));
    switch (value) {
      case ParenthesizedTree inner -> bindIn(inner.getExpression());
      case TypeCastTree cast -> bindIn(cast.getExpression());
      case ConditionalExpressionTree either ->
          List.of(either.getTrueExpression(), either.getFalseExpression()).forEach(this::bindIn);
      case SwitchExpressionTree choice -> choice.getCases().forEach(this::bindResults);
      default -> {
        // Its own type says what it is.
      }
    }
  }

  /** Binds the results of {@code branch}, with those of a switch expression inside its block. */
  private void bindResults(CaseTree branch) {
    if (branch.getBody() instanceof ExpressionTree result) {
      bindIn(result);
      return;
    }
    new TreeScanner<Void, Void>() {
      @Override
      public Void visitYield(YieldTree result, Void unused) {
        bindIn(result.getValue());
        return null;
      }
    }.scan(branch, null);
  }

  private void bindIn(TypeMirror type) {
    namedIn(type).stream().filter(this::isOurs).forEach(this::bind);
  }

  private TypeMirror typeOf(Tree tree) {
    return trees.getTypeMirror(new TreePath(getCurrentPath(), tree));
  }

  private void bind(TypeElement type) {
    if (found.putIfAbsent(elements.getBinaryName(type).toString(), isRegistered(type)) == null) {
      Stream.of(
              propertiesOf(type),
              Stream.of(type.getSuperclass()),
              type.getPermittedSubclasses().stream())
          .flatMap(types -> types)
          .forEach(this::bindIn);
    }
  }

  /** The types of what Jackson reads from {@code type}. An enum is written as its name. */
  private static Stream<TypeMirror> propertiesOf(TypeElement type) {
    if (type.getKind() == ElementKind.ENUM) {
      return Stream.empty();
    }
    var members = type.getEnclosedElements().stream().filter(JsonBoundTypes::isRead).toList();
    var isRecord = type.getKind() == ElementKind.RECORD;
    var fields =
        ElementFilter.fieldsIn(members).stream()
            .filter(field -> isRecord || field.getModifiers().contains(Modifier.PUBLIC));
    var getters =
        ElementFilter.methodsIn(members).stream()
            .filter(method -> method.getModifiers().contains(Modifier.PUBLIC))
            .filter(method -> method.getParameters().isEmpty())
            .filter(method -> method.getSimpleName().toString().matches("(get|is)\\p{Lu}.*"));
    return Stream.concat(
        fields.map(Element::asType), getters.map(ExecutableElement::getReturnType));
  }

  private static boolean isRead(Element member) {
    return !member.getModifiers().contains(Modifier.STATIC)
        && member.getAnnotation(JsonIgnore.class) == null;
  }

  /** The annotation also registers the classes declared inside the one that carries it. */
  private static boolean isRegistered(TypeElement type) {
    for (Element at = type; at instanceof TypeElement; at = at.getEnclosingElement()) {
      var registration = at.getAnnotation(RegisterForReflection.class);
      if (registration != null && (at.equals(type) || !registration.ignoreNested())) {
        return true;
      }
    }
    return false;
  }

  private boolean isOurs(TypeElement type) {
    return elements.getBinaryName(type).toString().startsWith(OURS);
  }

  /** The types that {@code type} names, as itself or in its type arguments. */
  private static Set<TypeElement> namedIn(TypeMirror type) {
    var named = new HashSet<TypeElement>();
    collect(type, named);
    return named;
  }

  private static void collect(TypeMirror type, Set<TypeElement> named) {
    switch (type) {
      case ArrayType array -> collect(array.getComponentType(), named);
      case IntersectionType all -> all.getBounds().forEach(bound -> collect(bound, named));
      case WildcardType wildcard ->
          Stream.of(wildcard.getExtendsBound(), wildcard.getSuperBound())
              .filter(Objects::nonNull)
              .forEach(bound -> collect(bound, named));
      case DeclaredType declared -> {
        var element = (TypeElement) declared.asElement();
        if (element.getNestingKind() == NestingKind.ANONYMOUS) {
          // Such as a TypeReference: what it extends names the type. A local record has a name.
          collect(element.getSuperclass(), named);
        } else {
          named.add(element);
        }
        declared.getTypeArguments().forEach(argument -> collect(argument, named));
      }
      default -> {
        // A primitive, null, or a type variable, which names no type here.
      }
    }
  }
}
