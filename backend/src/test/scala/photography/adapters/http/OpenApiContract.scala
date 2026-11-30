package photography.adapters.http

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import com.networknt.schema.{InputFormat, SchemaLocation, SchemaRegistry, SpecificationVersion}
import io.circe.{Json, JsonObject}
import io.circe.jawn.parse
import org.http4s.{Header, Headers, HttpRoutes, MediaType, Method, Request, Response, ServerSentEvent, Status, Uri}
import org.typelevel.ci.CIString
import photography.usecases.editing.EditingAccess
import photography.usecases.editing.EditingAccess.Protection

import scala.io.{Codec, Source}
import scala.jdk.CollectionConverters.*
import java.util.regex.Pattern

private[http] object OpenApiContract extends munit.Assertions:
  private val resource      = "specs/http-api.openapi.json"
  private val registry      = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
  private val pathParameter = "\\{([^}]+)\\}".r
  private val document      = Resource
    .fromAutoCloseable(IO.blocking(Source.fromResource(resource)(using Codec.UTF8)))
    .use(source => IO.blocking(source.mkString).flatMap(text => parse(text).liftTo[IO]))

  def checkRouteRegistration(definitions: List[Routes[IO]], editing: EditingAccess[IO]): IO[Unit] =
    document.flatMap: contract =>
      val paths   = requireObject(requireField(Node(contract, pointer = ""), "paths"))
      val methods = Vector(Method.GET, Method.HEAD, Method.POST, Method.PUT, Method.PATCH, Method.DELETE, Method.OPTIONS, Method.TRACE)
      paths.toIterable.toVector.traverse_ { case (template, pathDefinition) =>
        val uri        = buildProbeUri(template)
        val operations = requireObject(Node(pathDefinition, template))
        val metadata   = Set("parameters", "summary", "description", "servers")
        val declared   = operations.keys.filterNot(key => metadata.contains(key) || key.startsWith("x-")).toSet
        val documented = methods.filter(method => declared.contains(method.name.toLowerCase(java.util.Locale.ROOT))).toSet
        assertEquals(documented.size, declared.size, s"Unrecognized OpenAPI method at $template")
        val matches = methods.map: method =>
          val request = Request[IO](method, uri)
          method -> definitions.count(_.routes.isDefinedAt(request))
        val expected = methods.map(method => method -> (if documented.contains(method) then 1 else 0))
        assertEquals(matches, expected, s"Runtime routes differ from OpenAPI for $template")
        documented.toVector.traverse_ { method =>
          val request       = Request[IO](method, uri)
          val earlierGroups = definitions.takeWhile(definition => !definition.routes.isDefinedAt(request))
          val rejects       = earlierGroups.count(_.rejectMalformedPath.isDefinedAt(request))
          assertEquals(rejects, 0, s"A malformed-path handler matches $method $template")
          definitions.traverse_(definition => checkAdmission(contract, Node(pathDefinition, template), request, definition, editing))
        }
      }

  def checkRouteSourceInventory(routeGroupCount: Int): IO[Unit] =
    (document, RouteSourceInventory.collectRouteGroups).mapN: (contract, declarations) =>
      assertEquals(declarations.size, routeGroupCount, "Runtime route groups differ from inspected source groups")
      val paths      = requireObject(requireField(Node(contract, pointer = ""), "paths"))
      val documented = paths.toIterable.flatMap { case (template, pathDefinition) =>
        val path = pathParameter.replaceAllIn(template, "{}")
        requireObject(Node(pathDefinition, template)).toIterable.collect {
          case (method, operation) if operation.asObject.exists(_.contains("operationId")) =>
            RouteSourceInventory.Endpoint(method.toUpperCase(java.util.Locale.ROOT), path)
        }
      }.toSet
      val endpoints = declarations.flatten
      val declared  = endpoints.map(endpoint => endpoint.copy(path = endpoint.path.replace("{*}", "{}"))).toSet
      def describe(endpoints: Set[RouteSourceInventory.Endpoint]) =
        endpoints.toVector.map(endpoint => s"${endpoint.method} ${endpoint.path}").sorted.mkString(", ")
      val unpublished  = describe(declared -- documented)
      val unregistered = describe(documented -- declared)
      val duplicates   = describe(endpoints.groupBy(identity).collect { case (endpoint, matches) if matches.sizeIs > 1 => endpoint }.toSet)
      val differences  = s"Unpublished routes: [$unpublished]; unregistered operations: [$unregistered]; duplicate routes: [$duplicates]"
      assert(unpublished.isEmpty && unregistered.isEmpty && duplicates.isEmpty, differences)

  private def checkAdmission(contract: Json, path: Node, request: Request[IO], definition: Routes[IO], editing: EditingAccess[IO]): IO[Unit] =
    definition.routes.lift(request).traverse_ { route =>
      route.access match
        case Routes.Access.Public             => IO.unit
        case Routes.Access.Editor(protection) =>
          val method            = request.method
          val operation         = selectOperation(contract, path.pointer, method)
          val requiredHeaders   = readRequiredEditorHeaders(contract, path, operation)
          val connectionHeaders = Set("X-Editor-Session", "X-Editor-Tab", "X-Editor-Generation")
          val expectedHeaders   = protection match
            case Protection.ActiveTab | Protection.ChangeSpreads(_) | Protection.OwnPhotoSpread(_, _)         => connectionHeaders
            case Protection.OwnSpread(_) | Protection.OwnAlbumOpening(_) | Protection.OwnChapterOpening(_, _) =>
              connectionHeaders + "X-Editor-Grant"
          assertEquals(requiredHeaders, expectedHeaders, s"Editor credentials differ from OpenAPI for $method ${path.pointer}")
          val server = Routes.make(editing)(definition).orNotFound
          requiredHeaders.toVector.sorted.traverse_ { omitted =>
            val supplied = (requiredHeaders - omitted).toVector.map { name =>
              Header.Raw(CIString(name), "00000000-0000-0000-0000-000000000001")
            }
            server.run(request.withHeaders(Headers(supplied))).flatMap { denied =>
              assertEquals(denied.status, Status.BadRequest, s"Expected missing $omitted to reject $method ${path.pointer}")
              validateFiniteResponse(contract, path.pointer, method, denied)
            }
          }
    }

  private def readRequiredEditorHeaders(contract: Json, path: Node, operation: Node): Set[String] =
    readParameters(contract, path, operation).collect {
      case (("header", name), parameter) if name.startsWith("X-Editor-") && isRequired(parameter) => name
    }.toSet

  private def readParameters(contract: Json, path: Node, operation: Node): Map[(String, String), Node] =
    Vector(path, operation).flatMap { declaration =>
      declaration.value.asObject.flatMap(_("parameters")).flatMap(_.asArray).getOrElse(Vector.empty[Json]).zipWithIndex.map {
        case (value, index) =>
          val parameter = resolveReference(contract, Node(value, s"${declaration.pointer}/parameters/$index"))
          val location  = requireText(parameter, "in")
          val name      = requireText(parameter, "name")
          (location -> name) -> parameter
      }
    }.toMap

  private def requireText(node: Node, field: String): String =
    requireField(node, field).value.asString.getOrElse(fail(s"Expected text for $field at ${node.pointer}"))

  private def isRequired(parameter: Node): Boolean =
    parameter.value.asObject.flatMap(_("required")).flatMap(_.asBoolean).contains(true)

  private def buildProbeUri(template: String): Uri =
    val path = pathParameter.replaceAllIn(
      template,
      parameter => if parameter.group(1) === "version" then "0" * 64 else "00000000-0000-0000-0000-000000000001"
    )
    Uri.unsafeFromString(path)

  def checkRequestBody(path: String, method: Method, body: Json): IO[Unit] =
    document.flatMap: contract =>
      val operation = selectOperation(contract, path, method)
      validateRequestBody(contract, requireField(operation, "requestBody"), body)

  private def validateRequestBody(contract: Json, declaration: Node, body: Json): IO[Unit] =
    val requestBody = resolveReference(contract, declaration)
    val content     = requireField(requestBody, "content")
    val json        = requireField(content, "application/json")
    validate(requireField(json, "schema"), body)

  def buildCheckedRoutes(definitions: Routes[IO], access: EditingAccess[IO]): HttpRoutes[IO] =
    val routes = Routes.make(access)(definitions)
    cats.data.Kleisli: request =>
      routes(request).semiflatMap: response =>
        if definitions.routes.isDefinedAt(request) then checkMatchedResponse(request, response).as(response)
        else response.pure[IO]

  private def checkMatchedResponse(request: Request[IO], response: Response[IO]): IO[Unit] =
    document.flatMap: contract =>
      val paths      = requireField(Node(contract, pointer = ""), "paths")
      val actualPath = request.pathInfo.segments.map(_.decoded())
      val candidates = requireObject(paths).keys.toVector.flatMap { template =>
        val segments = template.stripPrefix("/").split("/").toVector
        val matches  = segments.size === actualPath.size &&
          segments.zip(actualPath).forall { case (declared, actual) => matchesSegment(declared, actual) }
        Option.when(matches)((path = template, literalSegments = segments.count(segment => pathParameter.findFirstIn(segment).isEmpty)))
      }
      val maybeSpecificity = candidates.map(_.literalSegments).maxOption
      val selected         = candidates.filter(candidate => maybeSpecificity.contains(candidate.literalSegments))
      selected match
        case Vector(candidate) =>
          val definition   = selectResponse(contract, candidate.path, request.method, response)
          val hasEvents    = definition.value.asObject.flatMap(_("content")).flatMap(_.asObject).exists(_.contains("text/event-stream"))
          val checkRequest =
            if response.status.isSuccess then
              val operation = selectOperation(contract, candidate.path, request.method)
              val path      = requireField(paths, candidate.path)
              validateAcceptedParameters(contract, path, operation, candidate.path, request) >>
                validateAcceptedBody(contract, operation, request)
            else IO.unit
          val checkResponse =
            if hasEvents then validateEventStream(definition, response)
            else validateFiniteResponse(contract, candidate.path, request.method, response)
          checkRequest >> checkResponse
        case _ => new AssertionError(s"Expected one OpenAPI path for ${request.method} ${request.pathInfo}").raiseError[IO, Unit]

  private def matchesSegment(template: String, actual: String): Boolean =
    pathParameter.findFirstMatchIn(template) match
      case None            => template === actual
      case Some(parameter) =>
        val prefix = Pattern.quote(template.take(parameter.start))
        val suffix = Pattern.quote(template.drop(parameter.end))
        actual.matches(s"$prefix.+$suffix")

  private def validateAcceptedParameters(contract: Json, path: Node, operation: Node, template: String, request: Request[IO]): IO[Unit] =
    val segments = template.stripPrefix("/").split("/").toVector.zip(request.pathInfo.segments)
    val captures = segments.flatMap { case (declared, actual) =>
      pathParameter.findFirstMatchIn(declared).map: parameter =>
        parameter.group(1) -> actual.decoded().drop(parameter.start).dropRight(declared.length - parameter.end)
    }.toMap

    readParameters(contract, path, operation).toVector.traverse_ { case ((location, name), parameter) =>
      val values = location match
        case "path"   => captures.get(name).toList
        case "query"  => request.uri.query.multiParams.get(name).toList.flatMap(_.toList)
        case "header" => request.headers.get(CIString(name)).toList.flatMap(_.toList.map(_.value))
        case other    => fail(s"Unsupported $other parameter at ${parameter.pointer}")
      val schema = requireField(parameter, "schema")
      IO.raiseWhen(values.isEmpty && isRequired(parameter))(new AssertionError(s"Missing required $location parameter $name at $template")) >>
        values.traverse_(value => validateParameter(schema, value))
    }

  private def validateParameter(schema: Node, value: String): IO[Unit] =
    requireText(schema, "type") match
      case "string"  => validate(schema, Json.fromString(value))
      case "integer" => value.toIntOption.fold(rejectParameter(schema, value))(number => validate(schema, Json.fromInt(number)))
      case "boolean" =>
        value match
          case "true"  => validate(schema, Json.True)
          case "false" => validate(schema, Json.False)
          case _       => rejectParameter(schema, value)
      case other => new AssertionError(s"Unsupported $other parameter type at ${schema.pointer}").raiseError[IO, Unit]

  private def rejectParameter(schema: Node, value: String): IO[Unit] =
    new AssertionError(s"Invalid parameter $value at ${schema.pointer}").raiseError[IO, Unit]

  private def validateAcceptedBody(contract: Json, operation: Node, request: Request[IO]): IO[Unit] =
    operation.value.asObject.flatMap(_("requestBody")).traverse_ { definition =>
      val declaration = Node(definition, s"${operation.pointer}/requestBody")
      val isJson      = request.contentType.exists(_.mediaType === MediaType.application.json)
      IO.raiseUnless(isJson)(new AssertionError(s"Expected an accepted JSON request body at ${operation.pointer}")) >>
        request.as[String].flatMap(text => parse(text).liftTo[IO]).flatMap(body => validateRequestBody(contract, declaration, body))
    }

  def checkFiniteResponse(path: String, method: Method, response: Response[IO]): IO[Unit] =
    document.flatMap(contract => validateFiniteResponse(contract, path, method, response))

  private def validateFiniteResponse(contract: Json, path: String, method: Method, response: Response[IO]): IO[Unit] =
    val definition = selectResponse(contract, path, method, response)
    checkHeaders(definition, response).flatMap { _ =>
      definition.value.asObject.flatMap(_("content")) match
        case None =>
          response.body.compile.count.flatMap: size =>
            IO.raiseWhen(size =!= 0L)(new AssertionError(s"Expected an empty ${response.status.code} response for $method $path, got $size bytes"))
        case Some(content) =>
          val mediaType = requireMediaType(response)
          val schema    = requireField(requireField(Node(content, s"${definition.pointer}/content"), mediaType), "schema")
          mediaType match
            case "application/json" => response.as[String].flatMap(text => parse(text).liftTo[IO]).flatMap(body => validate(schema, body))
            case "image/jpeg"       =>
              response.body.take(2).compile.toVector.flatMap: signature =>
                IO.raiseUnless(signature === Vector(0xff.toByte, 0xd8.toByte))(new AssertionError(s"Expected a JPEG response for $method $path"))
            case other =>
              new AssertionError(s"Cannot validate $other as a finite response for $method $path").raiseError[IO, Unit]
    }

  def checkEventStream(path: String, method: Method, response: Response[IO]): IO[Unit] =
    document.flatMap: contract =>
      val definition = selectResponse(contract, path, method, response)
      validateEventStream(definition, response)

  def checkEventPayloads(path: String, events: Vector[ServerSentEvent]): IO[Unit] =
    document.flatMap: contract =>
      val operation = selectOperation(contract, path, Method.GET)
      val response  = resolveReference(contract, requireField(requireField(operation, "responses"), "200"))
      val media     = requireField(requireField(response, "content"), "text/event-stream")
      val schemas   = requireField(media, "x-event-schemas")
      events.traverse_ { event =>
        (event.eventType, event.data) match
          case (Some(name), Some(data)) => parse(data).liftTo[IO].flatMap(payload => validate(requireField(schemas, name), payload))
          case (None, None)             => IO.unit
          case _                        => new AssertionError(s"Expected a named JSON event or comment at $path, got $event").raiseError[IO, Unit]
      }

  private def validateEventStream(definition: Node, response: Response[IO]): IO[Unit] =
    val mediaType = requireMediaType(response)
    val content   = requireField(definition, "content")
    val _         = requireField(content, "text/event-stream")
    IO.raiseUnless(mediaType === "text/event-stream")(new AssertionError(s"Expected an event stream at ${definition.pointer}, got $mediaType")) >>
      checkHeaders(definition, response)

  final private case class Node(value: Json, pointer: String)

  private def requireObject(node: Node): JsonObject =
    node.value.asObject.getOrElse(fail(s"Expected an OpenAPI object at ${node.pointer}"))

  private def selectOperation(contract: Json, path: String, method: Method): Node =
    val declaration = requireField(requireField(Node(contract, pointer = ""), "paths"), path)
    requireField(declaration, method.name.toLowerCase(java.util.Locale.ROOT))

  private def selectResponse(contract: Json, path: String, method: Method, response: Response[IO]): Node =
    val responses = requireField(selectOperation(contract, path, method), "responses")
    resolveReference(contract, requireField(responses, response.status.code.toString))

  private def requireField(node: Node, field: String): Node =
    val escaped = field.replace("~", "~0").replace("/", "~1")
    val pointer = s"${node.pointer}/$escaped"
    node.value.asObject.flatMap(_(field)) match
      case Some(value) => Node(value, pointer)
      case None        => fail(s"OpenAPI does not declare $pointer")

  private def resolveReference(contract: Json, node: Node): Node =
    node.value.asObject.flatMap(_("$ref")).flatMap(_.asString) match
      case Some(reference) if reference.startsWith("#/") =>
        reference.stripPrefix("#/").split("/").foldLeft(Node(contract, pointer = "")): (parent, segment) =>
          requireField(parent, segment.replace("~1", "/").replace("~0", "~"))
      case Some(reference) => fail(s"Unsupported OpenAPI reference $reference at ${node.pointer}")
      case None            => node

  private def requireMediaType(response: Response[IO]): String =
    response.contentType.map(_.mediaType).fold(fail(s"Expected Content-Type for ${response.status}")): mediaType =>
      s"${mediaType.mainType}/${mediaType.subType}"

  private def checkHeaders(definition: Node, response: Response[IO]): IO[Unit] =
    val headers = definition.value.asObject.flatMap(_("headers")).flatMap(_.asObject).getOrElse(JsonObject.empty)
    headers.keys.toVector.traverse_ { key =>
      val schema = requireField(requireField(requireField(definition, "headers"), key), "schema")
      response.headers.get(CIString(key)) match
        case Some(values) => values.toList.traverse_(header => validate(schema, Json.fromString(header.value)))
        case None         => new AssertionError(s"Expected $key for ${definition.pointer}").raiseError[IO, Unit]
    }

  private def validate(schema: Node, instance: Json): IO[Unit] =
    IO.blocking:
      val location = SchemaLocation.of(s"classpath:$resource#${schema.pointer}")
      val errors   = registry.getSchema(location).validate(instance.noSpaces, InputFormat.JSON).asScala.toVector
      assert(errors.isEmpty, s"OpenAPI mismatch at ${schema.pointer}: ${errors.mkString("; ")}")
