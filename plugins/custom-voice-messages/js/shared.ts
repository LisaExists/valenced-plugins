export type BitrateKbps = 32 | 48 | 64

export interface CustomVoiceMessagesSettings {
	skipConfirmation: boolean
	bitrateKbps: BitrateKbps
}

export const DEFAULT_SETTINGS: CustomVoiceMessagesSettings = {
	skipConfirmation: false,
	bitrateKbps: 32,
}

export function normalizeSettings(
	raw: Partial<CustomVoiceMessagesSettings> | undefined,
): CustomVoiceMessagesSettings {
	const bitrate = raw?.bitrateKbps
	return {
		skipConfirmation: Boolean(raw?.skipConfirmation),
		bitrateKbps:
			bitrate === 32 || bitrate === 48 || bitrate === 64
				? bitrate
				: DEFAULT_SETTINGS.bitrateKbps,
	}
}
