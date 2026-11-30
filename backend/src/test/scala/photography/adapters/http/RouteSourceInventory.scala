package photography.adapters.http

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import scala.meta.*
import scala.meta.parsers.*
import scala.meta.transversers.*
import java.nio.file.{Files, Path}
import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*

private[http] object RouteSourceInventory extends munit.Assertions:
  final case class Endpoint(method: String, path: String)

  def collectRouteGroups: IO[Vector[Vector[Endpoint]]] =
    val directory = Path.of("src", "main", "scala", "photography", "adapters", "http")
    Resource.fromAutoCloseable(IO.blocking(Files.walk(directory))).use: entries =>
      IO.blocking:
        entries.iterator().asScala.filter(_.getFileName.toString.endsWith(".scala")).toVector.flatMap: file =>
          readRoutes(Files.readString(file), file.getFileName.toString)

  private def readRoutes(source: String, filename: String) =
    given Dialect = dialects.Scala3
    val tree      = source.parse[Source].get
    tree.collect {
      case definition: Defn.Def if definition.name.value === "routes" && definition.mods.exists {
            case _: Mod.Override => true
            case _               => false
          } =>
        definition.body match
          case Term.PartialFunction(cases) => cases.toVector.flatMap(declaration => readCase(declaration, filename))
          case body                        => fail(s"Expected literal route cases in $filename:${body.pos.startLine + 1}")
    }.toVector

  private def readCase(declaration: Case, filename: String) =
    def failUnsupported(pattern: Pat): Nothing =
      fail(s"Unsupported route pattern in $filename:${pattern.pos.startLine + 1}: $pattern")

    @tailrec
    def readMethods(pending: List[Pat], methods: Vector[String]): Vector[String] = pending match
      case Nil                                       => methods
      case Term.Name(method) :: remaining            => readMethods(remaining, methods :+ method)
      case Pat.Alternative(left, right) :: remaining => readMethods(left :: right :: remaining, methods)
      case other :: _                                => failUnsupported(other)

    @tailrec
    def readSegments(pattern: Pat, segments: List[String]): List[String] = pattern match
      case Term.Name("Root")                                                             => segments
      case Pat.ExtractInfix.After_4_6_0(head, Term.Name(":?"), _)                        => readSegments(head, segments)
      case Pat.ExtractInfix.After_4_6_0(head, Term.Name("/"), Pat.ArgClause(List(tail))) =>
        val segment = tail match
          case Lit.String(literal)                                                                   => literal
          case _: Pat.Wildcard                                                                       => "{*}"
          case Pat.Extract.After_4_6_0(Term.Name("CanonicalId" | "MetadataAlbumId" | "Location"), _) => "{}"
          case Pat.Extract.After_4_6_0(Term.Name("Version"), _)                                      => "{}.jpg"
          case other                                                                                 => failUnsupported(other)
        readSegments(head, segment :: segments)
      case other => failUnsupported(other)

    @tailrec
    def readEndpoint(pattern: Pat): Vector[Endpoint] = pattern match
      case Pat.Bind(_, inner)                                                               => readEndpoint(inner)
      case Pat.ExtractInfix.After_4_6_0(head, Term.Name(":?"), _)                           => readEndpoint(head)
      case Pat.ExtractInfix.After_4_6_0(method, Term.Name("->"), Pat.ArgClause(List(path))) =>
        val template = readSegments(path, List.empty[String]).mkString("/", "/", "")
        readMethods(List(method), Vector.empty[String]).map(Endpoint(_, template))
      case other => failUnsupported(other)

    if declaration.cond.nonEmpty then failUnsupported(declaration.pat)
    else readEndpoint(declaration.pat)
