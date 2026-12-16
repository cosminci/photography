package photography

import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices
import munit.FunSuite

final class ArchitectureTest extends FunSuite:
  test("should respect backend dependency boundaries"):
    val testClassLocation          = classOf[ArchitectureTest].getProtectionDomain.getCodeSource.getLocation.toURI.toString
    val excludeTests: ImportOption = location => !location.contains(testClassLocation)
    val classes                    = ClassFileImporter().withImportOption(excludeTests).importPackages("photography")

    val forbidden = Vector(
      "domain"              -> Vector("capabilities", "ports", "usecases", "adapters", "app"),
      "capabilities"        -> Vector("domain", "ports", "usecases", "adapters", "app"),
      "ports"               -> Vector("capabilities", "usecases", "adapters", "app"),
      "usecases"            -> Vector("adapters", "app"),
      "adapters"            -> Vector("app"),
      "adapters.sqlite"     -> Vector("usecases"),
      "adapters.filesystem" -> Vector("usecases"),
      "adapters.imageio"    -> Vector("usecases")
    )
    forbidden.foreach: (layer, dependencies) =>
      noClasses()
        .that()
        .resideInAPackage(s"photography.$layer..")
        .should()
        .dependOnClassesThat()
        .resideInAnyPackage(dependencies.map(dependency => s"photography.$dependency..")*)
        .check(classes)
    slices().matching("photography.adapters.(*)..").should().notDependOnEachOther().check(classes)
