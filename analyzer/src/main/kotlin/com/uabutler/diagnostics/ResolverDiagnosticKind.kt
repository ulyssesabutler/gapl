package com.uabutler.diagnostics

import com.uabutler.util.Protocol

sealed interface ResolverDiagnosticKind : DiagnosticKind {

    data class UnresolvedSymbol(val name: String) : ResolverDiagnosticKind {
        override val message get() = "Unresolved symbol '$name'"
    }

    data class Redeclaration(val name: String) : ResolverDiagnosticKind {
        override val message get() = "Redeclaration of '$name'"
    }

    data class StandardLibraryNameClash(val name: String) : ResolverDiagnosticKind {
        override val message get() = "'$name' is already defined by the standard library; a definition cannot take its name"
    }

    data class BuiltInNameClash(val name: String) : ResolverDiagnosticKind {
        override val message get() = "'$name' is the name of a built-in function; a definition cannot take it"
    }

    data class IntegerComparedWithDatatype(val integerText: String, val datatypeText: String) : ResolverDiagnosticKind {
        override val message get() =
            "Cannot compare '$integerText', an integer, with '$datatypeText', a datatype: a static `if` compares " +
                "integers with integers, or datatypes with datatypes"
    }

    data class CannotUseAsGenericParameterValue(val identifierText: String) : ResolverDiagnosticKind {
        override val message get() = "'$identifierText' cannot be used as a generic parameter value"
    }

    data class UnexpectedStaticExpressionParameters(val identifierText: String) : ResolverDiagnosticKind {
        override val message get() = "Unexpected parameters for '$identifierText' in static expression"
    }

    data object UnsupportedLogicalOperatorsInStaticExpression : ResolverDiagnosticKind {
        override val message get() = "Logical && / || are not supported in static expressions yet"
    }

    data object UnexpectedAccessorInStaticExpression : ResolverDiagnosticKind {
        override val message get() = "Unexpected accessor expression in static expression"
    }

    data object UnexpectedWireInStaticExpression : ResolverDiagnosticKind {
        override val message get() = "Unexpected use of 'wire' in static expression"
    }

    data object UnsupportedTransformer : ResolverDiagnosticKind {
        override val message get() = "Transformers are not supported yet"
    }

    data class InvalidDeclarationType(val identifierText: String) : ResolverDiagnosticKind {
        override val message get() = "'$identifierText' cannot be declared with this type"
    }

    data object ExpectedCircuitExpressionGotValueExpression : ResolverDiagnosticKind {
        override val message get() =
            "This looks like a value expression (an integer, boolean, or arithmetic/comparison expression) - circuit expressions must reference a wire, an interface, or a function call instead"
    }

    data object UnexpectedAccessorOnCircuitExpression : ResolverDiagnosticKind {
        override val message get() =
            "Cannot use an accessor ('.', '[i]', or '[a:b]') here - accessors can only be applied to a circuit node reference or an interface expression"
    }

    data object UnexpectedAccessorOnAnonymousInterface : ResolverDiagnosticKind {
        override val message get() = "Unexpected accessor on an interface expression"
    }

    data object UnsupportedSliceAccess : ResolverDiagnosticKind {
        override val message get() = "Unexpected access operation on a slice - not yet supported"
    }

    data object UnsupportedProtocolAccessor : ResolverDiagnosticKind {
        override val message get() = "Protocol accessors are not supported yet"
    }

    data class UnexpectedCircuitNodeParameters(val identifierText: String) : ResolverDiagnosticKind {
        override val message get() = "Unexpected parameters for '$identifierText' in circuit node expression"
    }

    data object UnexpectedAccessorInInterfaceExpression : ResolverDiagnosticKind {
        override val message get() = "Unexpected accessor in interface expression"
    }

    data class NotAnInterfaceTypedGenericParameter(val identifierText: String) : ResolverDiagnosticKind {
        override val message get() = "'$identifierText' is not an interface-typed generic parameter"
    }

    data class UnexpectedGenericInterfaceParameters(val identifierText: String) : ResolverDiagnosticKind {
        override val message get() = "Unexpected parameters for generic interface '$identifierText'"
    }

    data class CannotUseInInterfaceExpression(val identifierText: String) : ResolverDiagnosticKind {
        override val message get() = "Cannot use '$identifierText' in an interface expression"
    }

    data object ExpectedInterfaceExpression : ResolverDiagnosticKind {
        override val message get() = "Expected an interface expression"
    }

    data class UnknownProtocol(val name: String) : ResolverDiagnosticKind {
        override val message get() = "Unknown protocol '@$name' (expected @pure, @valid or @ready_valid)"
    }

    data object DatatypeNeedsDeclaration : ResolverDiagnosticKind {
        override val message get() = "A channel typed by a datatype must be named: write `declare name: <datatype>`"
    }

    data object ChoiceNotYetSupported : ResolverDiagnosticKind {
        override val message get() = "`choice` datatypes are not yet supported (deferred from layer 2's first implementation)"
    }

    data object GenericFunctionParameterNotAllowed : ResolverDiagnosticKind {
        override val message get() =
            "A generic function parameter (`(I: …) -> …`) can only be declared by a built-in combinator"
    }

    data class LambdaNotAccepted(val functionName: String) : ResolverDiagnosticKind {
        override val message get() = "'$functionName' does not take a lambda - only built-in combinators such as map_stages do"
    }

    data class NotADatatype(val identifierText: String) : ResolverDiagnosticKind {
        override val message get() = "'$identifierText' is not a datatype"
    }

    data class InvalidSpacing(val written: String) : ResolverDiagnosticKind {
        override val message get() = "A spacing is a number of cycles from 1 to ${1 shl 16}, or '*' - not '$written'"
    }

    data class SpacingOnNonValid(val protocol: Protocol) : ResolverDiagnosticKind {
        override val message get() =
            "Only @valid takes a spacing, not $protocol: it is a promise a @valid function needs because it cannot refuse an item"
    }

    data object SpacingOnCall : ResolverDiagnosticKind {
        override val message get() =
            "A spacing belongs on the function's definition, not on a call - a call-site annotation only marks an island"
    }

    data class ArrayOfCalls(val name: String) : ResolverDiagnosticKind {
        override val message get() =
            "'$name' declares an array of calls - an array holds channels; for c copies of a function over an array, use map_channels"
    }

    data object ProtocolAnnotationOnNonCall : ResolverDiagnosticKind {
        override val message get() =
            "A protocol annotation here must follow a function call - at a call site it marks an island"
    }
}
