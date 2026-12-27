package ie.gaus.rocksteady;

/// The samples of the sampler at one position in a function.
///
/// @param position the position in the script
/// @param samples the number of samples at this position
/// @see FunctionReport#hotLines()
public record LineTime(JsFrame position, long samples) {}
