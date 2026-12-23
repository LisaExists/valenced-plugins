/* Decor Classic attribution: Fiery and Bwlok. Valenced port: LisaExists. GPL-3.0. */

import { Design } from '@valenced/discord/design'
import { useEffect, useState } from 'react'
import { FlatList, Pressable, ScrollView, StyleSheet, View } from 'react-native'
import { errorMessage, getPresets } from '../api'
import { DECOR_SKU_ID } from '../constants'
import { getAuthSnapshot } from '../stores/auth'
import { selectDecoration } from '../stores/currentUser'
import DecorationImage from './DecorationImage'
import CreatedBy from './UserNames'
import type { Decoration, Preset } from '../types'

const styles = StyleSheet.create({
	container: { padding: 16, gap: 12 },
	preset: { padding: 12, gap: 6 },
	row: { gap: 8, paddingVertical: 8 },
	card: { width: 106, alignItems: 'center', padding: 6, gap: 4 },
	error: { padding: 16 },
})

export default function Presets({
	onBack,
	onApplied,
	accountId,
}: {
	onBack: () => void
	onApplied: () => void
	accountId: string
}) {
	const { Button, Card, Text } = Design
	const [presets, setPresets] = useState<Preset[]>([])
	const [loading, setLoading] = useState(true)
	const [error, setError] = useState<string | null>(null)
	const [applying, setApplying] = useState<string | null>(null)

	useEffect(() => {
		let active = true
		void getPresets()
			.then(value => {
				if (active) {
					setPresets(value)
					setError(null)
				}
			})
			.catch(reason => {
				if (active) setError(errorMessage(reason))
			})
			.finally(() => {
				if (active) setLoading(false)
			})
		return () => {
			active = false
		}
	}, [])

	const apply = async (decoration: Decoration) => {
		if (decoration.reviewed === false || applying) return
		const auth = getAuthSnapshot()
		if (auth.accountId !== accountId || !auth.token) {
			setError(
				'Authorization changed. Return to Decor settings and reopen presets.',
			)
			return
		}
		setApplying(decoration.hash)
		setError(null)
		try {
			await selectDecoration(decoration, accountId)
			onApplied()
		} catch (reason) {
			setError(errorMessage(reason))
		} finally {
			setApplying(null)
		}
	}

	return (
		<ScrollView contentContainerStyle={styles.container}>
			<Button text="Back to decorations" variant="secondary" onPress={onBack} />
			<Text variant="heading-lg/semibold">Decor presets</Text>
			{loading ? <Text>Loading presets…</Text> : null}
			{error ? (
				<View style={styles.error}>
					<Text>{error}</Text>
					<Button
						text="Retry"
						variant="secondary"
						onPress={() => {
							setLoading(true)
							setError(null)
							void getPresets()
								.then(setPresets)
								.catch(reason => setError(errorMessage(reason)))
								.finally(() => setLoading(false))
						}}
					/>
				</View>
			) : null}
			{!loading && !error && presets.length === 0 ? (
				<Text>No presets are available right now.</Text>
			) : null}
			{presets.map(preset => (
				<Card
					key={preset.id}
					variant="secondary"
					border="faint"
					style={styles.preset}
				>
					<Text variant="heading-md/semibold">{preset.name}</Text>
					{preset.description ? <Text>{preset.description}</Text> : null}
					<CreatedBy ids={preset.authorIds} variant="eyebrow" />
					<FlatList
						horizontal
						data={preset.decorations}
						keyExtractor={item => item.hash}
						contentContainerStyle={styles.row}
						showsHorizontalScrollIndicator={false}
						ListEmptyComponent={<Text>This preset has no decorations.</Text>}
						renderItem={({ item }) => {
							const eligible = item.reviewed !== false
							return (
								<Pressable
									accessibilityRole="button"
									accessibilityLabel={`${item.alt || 'Unnamed decoration'}${eligible ? '' : ', unavailable'}`}
									disabled={!eligible || applying !== null}
									onPress={() => void apply(item)}
									style={({ pressed }) => [
										styles.card,
										pressed && eligible ? { opacity: 0.72 } : null,
									]}
								>
									<DecorationImage
										decoration={{
											asset: `${item.animated ? 'a_' : ''}${item.hash}`,
											skuId: DECOR_SKU_ID,
										}}
									/>
									<Text numberOfLines={2}>{item.alt || 'Unnamed'}</Text>
									{!eligible ? (
										<Text variant="eyebrow">Unavailable</Text>
									) : null}
									{applying === item.hash ? (
										<Text variant="eyebrow">Applying…</Text>
									) : null}
								</Pressable>
							)
						}}
					/>
				</Card>
			))}
		</ScrollView>
	)
}
